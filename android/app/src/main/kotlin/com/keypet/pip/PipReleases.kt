package com.keypet.pip

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

internal object PipReleases {
    private const val REPO = "https://github.com/BYsquad/Pip-KeyPet"
    private const val API = "https://api.github.com/repos/BYsquad/Pip-KeyPet/releases?per_page=60"
    private val tagPattern = Regex("v?[0-9]+(?:[.][0-9]+){1,2}(?:-[a-zA-Z0-9.]+)?")
    private val apkPattern = Regex("Pip-Android-[0-9]+[.][0-9]+(?:[.][0-9]+)?(?:-rc[.][0-9]+)?[.]apk")
    private val firmware = setOf("keypet-c.bin", "keypet.bin")
    private val patch = Regex("pip-[0-9a-f]{64}-[0-9a-f]{64}[.]delta")
    private val hash = Regex("sha256:[0-9a-f]{64}")
    private fun supported(name: String) = name in firmware || apkPattern.matches(name) || patch.matches(name)

    data class Asset(val tag: String, val name: String, val size: Int, val digest: String?) {
        val url: String get() = "$REPO/releases/download/$tag/$name"
        val isApk: Boolean get() = apkPattern.matches(name)
        val isPatch: Boolean get() = patch.matches(name)

        val version get() = if (isApk) name.removePrefix("Pip-Android-").removeSuffix(".apk") else tag.removePrefix("v")

        fun download(output: OutputStream, progress: (Int) -> Unit) {
            val max = (if (isApk) 150 else if (isPatch) 1 else 4) * 1024 * 1024
            val min = if (isPatch) 65 else 1024
            check(supported(name) && (!isPatch || hash.matches(digest.orEmpty())) &&
                (size in min..max || (size == -1 && digest != null))) { "Недопустимый размер файла" }
            val hash = MessageDigest.getInstance("SHA-256")
            var expected = size
            val received = get(url, if (size > 0) size else max, { length ->
                if (size == -1) {
                    check(length in min..max) { "Не удалось проверить размер файла" }
                    expected = length
                }
            }) { bytes, count, total ->
                progress((total * 100L / expected).toInt().coerceAtMost(99))
                hash.update(bytes, 0, count)
                output.write(bytes, 0, count)
            }
            check(received == expected) { "Размер файла с GitHub не совпал" }
            if (digest != null) {
                val actual = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                check(digest == "sha256:$actual") { "Контрольная сумма файла не совпала" }
            }
            progress(100)
        }
    }

    // Reverse patches are attached to the newer release, so search across tags.
    fun delta(assets: List<Asset>, target: Asset, base: String): Asset? {
        if (target.name !in firmware || !hash.matches(target.digest.orEmpty()) ||
            !hash.matches("sha256:$base")) return null
        val name = "pip-$base-${target.digest!!.removePrefix("sha256:")}.delta"
        return assets.firstOrNull { it.name == name && hash.matches(it.digest.orEmpty()) &&
            (it.size == -1 || it.size in 65..1_048_576 && (target.size == -1 || it.size < target.size)) }
    }

    private val versionPattern = Regex("v?([0-9]+)[.]([0-9]+)(?:[.]([0-9]+))?(?:-rc[.]([0-9]+))?")

    private data class Version(val major: Int, val minor: Int, val patch: Int, val rc: Int) : Comparable<Version> {
        override fun compareTo(other: Version) = compareValuesBy(this, other,
            Version::major, Version::minor, Version::patch, Version::rc)
    }

    private fun parse(value: String): Version? {
        val parts = versionPattern.matchEntire(value)?.groupValues ?: return null
        return Version(parts[1].toIntOrNull() ?: return null, parts[2].toIntOrNull() ?: return null,
            parts[3].ifEmpty { "0" }.toIntOrNull() ?: return null,
            parts[4].ifEmpty { Int.MAX_VALUE.toString() }.toIntOrNull() ?: return null)
    }

    fun select(assets: List<Asset>, installed: String, apk: Boolean, previous: Boolean = false): Asset? {
        val current = parse(installed) ?: return null
        return assets.mapNotNull { asset ->
            if (asset.isPatch || asset.isApk != apk) return@mapNotNull null
            val version = parse(asset.version) ?: return@mapNotNull null
            if (if (previous) version < current else version > current) asset to version else null
        }.maxWithOrNull(compareBy({ it.second }, { it.first.name == "keypet-c.bin" }))?.first
    }

    fun assets(releases: JSONArray): List<Asset> = buildList {
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            val files = release.getJSONArray("assets")
            for (j in 0 until files.length()) {
                val file = files.getJSONObject(j)
                add(Asset(release.getString("tag_name"), file.getString("name"), file.getInt("size"),
                    if (file.isNull("digest")) null else file.getString("digest")))
            }
        }
    }

    private class RateLimit : IllegalStateException("GitHub временно ограничил число запросов. Повторите проверку позже.")

    private fun page(address: String): String {
        val body = ByteArrayOutputStream()
        get(address, 2_097_152) { bytes, count, _ -> body.write(bytes, 0, count) }
        return body.toString("UTF-8")
    }

    // Public release pages remain available when the anonymous API quota is exhausted.
    internal fun publicReleases(fetch: (String) -> String): JSONArray {
        val tags = Regex("""href="/BYsquad/Pip-KeyPet/releases/tag/([^"]+)"""")
            .findAll(fetch("$REPO/releases")).map { it.groupValues[1] }
            .filter { it.length <= 64 && tagPattern.matches(it) }.distinct().take(3)
        val result = JSONArray()
        for (tag in tags) {
            val files = JSONArray()
            val prefix = "/BYsquad/Pip-KeyPet/releases/download/$tag/"
            for (row in fetch("$REPO/releases/expanded_assets/$tag").split("</li>")) {
                val name = row.substringAfter("href=\"" + prefix, "").substringBefore('"')
                if (!supported(name)) continue
                val digest = Regex("sha256:[0-9a-f]{64}").find(row)?.value ?: continue
                files.put(JSONObject().put("name", name).put("size", -1).put("digest", digest))
            }
            if (files.length() > 0) result.put(JSONObject().put("tag_name", tag)
                .put("assets", files).put("prerelease", "-rc." in tag))
        }
        if (result.length() == 0) throw RateLimit()
        return result
    }

    fun load(): JSONArray {
        val source = try {
            JSONArray(page(API))
        } catch (_: RateLimit) {
            return publicReleases(::page)
        }
        val result = JSONArray()
        for (i in 0 until source.length()) {
            val release = source.optJSONObject(i) ?: continue
            val tag = release.optString("tag_name")
            if (release.optBoolean("draft") || tag.length > 64 || !tagPattern.matches(tag)) continue
            val rawAssets = release.optJSONArray("assets") ?: continue
            val assets = JSONArray()
            for (j in 0 until rawAssets.length()) {
                val asset = rawAssets.optJSONObject(j) ?: continue
                val name = asset.optString("name")
                if (asset.optString("state") != "uploaded" || !supported(name)) continue
                assets.put(JSONObject().put("name", name).put("state", "uploaded")
                    .put("size", asset.optInt("size")).put("digest", asset.opt("digest")))
            }
            if (assets.length() > 0) result.put(JSONObject().put("tag_name", tag)
                .put("prerelease", release.optBoolean("prerelease")).put("body", release.optString("body").take(16_384))
                .put("assets", assets))
        }
        return result
    }

    private fun get(address: String, limit: Int, onSize: (Int) -> Unit = {}, consume: (ByteArray, Int, Int) -> Unit): Int {
        val request = URL(address).openConnection() as HttpURLConnection
        request.connectTimeout = 12_000
        request.readTimeout = 20_000
        request.setRequestProperty("User-Agent", "Pip-KeyPet Android")
        try {
            val status = request.responseCode
            if ((status == 403 && request.getHeaderField("X-RateLimit-Remaining") == "0") || status == 429) {
                throw RateLimit()
            }
            check(status == 200) { "GitHub ответил HTTP $status" }
            onSize(request.contentLength)
            return request.inputStream.use { input ->
                var total = 0
                val chunk = ByteArray(8192)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    total += count
                    check(total <= limit) { "Ответ GitHub превышает ожидаемый размер" }
                    consume(chunk, count, total)
                }
                total
            }
        } catch (e: IOException) {
            throw IOException("Не удалось связаться с GitHub. Проверьте подключение к интернету и повторите попытку.", e)
        } finally {
            request.disconnect()
        }
    }
}
