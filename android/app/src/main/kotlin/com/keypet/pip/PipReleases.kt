package com.keypet.pip

import java.io.ByteArrayOutputStream
import java.io.IOException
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

    data class Asset(val tag: String, val name: String, val size: Int, val digest: String?) {
        val url: String get() = "$REPO/releases/download/$tag/$name"
        val isApk: Boolean get() = apkPattern.matches(name)

        fun firmwareBytes(): ByteArray {
            check(name in firmware && size in 1024..4 * 1024 * 1024) { "Недопустимый размер прошивки" }
            val image = get(url, size)
            check(image.size == size) { "Размер файла с GitHub не совпал" }
            if (digest != null) {
                val hash = MessageDigest.getInstance("SHA-256").digest(image)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                check(digest == "sha256:$hash") { "Контрольная сумма прошивки не совпала" }
            }
            return image
        }
    }

    fun load(): JSONArray {
        val source = JSONArray(get(API, 1_048_576).decodeToString())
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
                if (asset.optString("state") != "uploaded" || (name !in firmware && !apkPattern.matches(name))) continue
                assets.put(JSONObject().put("name", name).put("state", "uploaded")
                    .put("size", asset.optInt("size")).put("digest", asset.opt("digest")))
            }
            if (assets.length() > 0) result.put(JSONObject().put("tag_name", tag)
                .put("prerelease", release.optBoolean("prerelease")).put("body", release.optString("body").take(16_384))
                .put("assets", assets))
        }
        return result
    }

    fun find(releases: JSONArray?, tag: String, name: String): Asset? {
        if (releases == null || tag.length > 64 || !tagPattern.matches(tag) ||
            (name !in firmware && !apkPattern.matches(name))) return null
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            if (release.getString("tag_name") != tag) continue
            val assets = release.getJSONArray("assets")
            for (j in 0 until assets.length()) {
                val asset = assets.getJSONObject(j)
                if (asset.getString("name") == name) return Asset(tag, name, asset.getInt("size"),
                    if (asset.isNull("digest")) null else asset.getString("digest"))
            }
        }
        return null
    }

    private fun get(address: String, limit: Int): ByteArray {
        val request = URL(address).openConnection() as HttpURLConnection
        request.connectTimeout = 12_000
        request.readTimeout = 20_000
        request.setRequestProperty("User-Agent", "Pip-KeyPet Android")
        try {
            val status = request.responseCode
            if ((status == 403 && request.getHeaderField("X-RateLimit-Remaining") == "0") || status == 429) {
                error("GitHub временно ограничил число запросов. Повторите проверку позже.")
            }
            check(status == 200) { "GitHub ответил HTTP $status" }
            return request.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    check(output.size() + count <= limit) { "Ответ GitHub превышает ожидаемый размер" }
                    output.write(chunk, 0, count)
                }
                output.toByteArray()
            }
        } catch (e: IOException) {
            throw IOException("Не удалось связаться с GitHub. Проверьте подключение к интернету и повторите попытку.", e)
        } finally {
            request.disconnect()
        }
    }
}
