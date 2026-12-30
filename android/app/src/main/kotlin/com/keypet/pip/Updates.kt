package com.keypet.pip

import android.app.Application
import com.keypet.pip.DownloadService.Companion.Transfer
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import com.keypet.pip.PipReleases.Asset
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal class Updates @JvmOverloads constructor(
    private val app: Application,
    private val load: () -> JSONArray = PipReleases::load,
    private val transfer: (Asset, OutputStream, (Int) -> Unit) -> Unit = Asset::download,
) : AndroidViewModel(app) {
    val installed = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
    var releases by mutableStateOf<JSONArray?>(null)
        private set
    var checking by mutableStateOf(false)
    var checkError by mutableStateOf<String?>(null)
    private var assets by mutableStateOf(emptyList<Asset>())
    private var prompted = false
    var selected by mutableStateOf<Asset?>(null)
        private set
    var previous by mutableStateOf(false)
    var progress by mutableStateOf<Int?>(null)
    var error by mutableStateOf<String?>(null)
    var writing by mutableStateOf(false)
    var launchInstaller by mutableStateOf(false)
    private var target: String? = null
    var fromVersion: String? = null
        private set
    private var job: Job? = null
    private var downloadStatus: Transfer? = null
    private var image: FirmwareTransfer? = null
    private var base: String? = null
    var patch by mutableStateOf<Asset?>(null)
        private set
    var legacy by mutableStateOf(false)
        private set
    private var apk: File? = null

    init { checkUpdates() }

    fun checkUpdates() {
        if (checking || selected != null) return
        checking = true
        checkError = null
        viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { load() }
                assets = PipReleases.assets(list)
                releases = list
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkError = e.message ?: "Не удалось получить релизы GitHub"
            } finally {
                checking = false
            }
        }
    }

    fun rollback(version: String) = PipReleases.select(assets, version, false, previous = true)

    fun offer(state: PanelState) {
        if (prompted || checking || releases == null || state.progress in 0..99) return
        val update = PipReleases.select(assets, installed, true)
            ?: PipReleases.select(assets, state.config?.optString("ver").orEmpty(), false)
        if (update != null) open(update, state)
    }

    fun manual(payload: JSONObject, state: PanelState) {
        val back = payload.optString("action") == "rollback"
        val file = if (back) rollback(state.config?.optString("ver").orEmpty())
            else assets.firstOrNull { it.tag == payload.optString("tag") && it.name == payload.optString("asset") }
        if (file != null && !file.isPatch) open(file, state, back)
    }

    private fun open(file: Asset, state: PanelState, back: Boolean = false) {
        if (selected != null || state.progress in 0..99) return
        prompted = true
        selected = file
        target = state.pairedAddress
        fromVersion = state.config?.optString("ver")
        base = state.config?.takeIf { state.fastLink && it.optInt("otaFast") == 1 }?.optString("otaBase")
        patch = PipReleases.delta(assets, file, base.orEmpty())
        legacy = false
        previous = back
    }

    override fun onCleared() {
        downloadStatus?.finish()
    }

    fun close() {
        downloadStatus?.finish()
        downloadStatus = null
        job?.cancel()
        job = null
        selected = null
        progress = null
        error = null
        writing = false
        launchInstaller = false
        image = null
        apk = null
    }

    fun useFullImage() {
        if (progress != null) return
        patch = null
        legacy = true
    }

    fun download() {
        val file = selected ?: return
        val candidate = patch
        if (progress != null) return
        progress = 0
        error = null
        val status = Transfer(if (file.isApk) "Обновление Pip" else "Прошивка Пипа", ::close)
        downloadStatus = status
        job = viewModelScope.launch {
            try {
                status.start(app)
                val result = withContext(Dispatchers.IO) {
                    var last = 0
                    val report: (Int) -> Unit = { percent ->
                        ensureActive()
                        if (percent != last && percent < 100) {
                            last = percent
                            launch(Dispatchers.Main) {
                                progress = percent
                                status.update(percent)
                            }
                        }
                    }
                    if (file.isApk) {
                        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
                        val cutoff = System.currentTimeMillis() - 86_400_000L
                        dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
                        val tmp = File.createTempFile("pip-", ".apk", dir)
                        try {
                            tmp.outputStream().buffered().use { transfer(file, it, report) }
                            val info = app.packageManager.getPackageArchiveInfo(tmp.path, 0)
                            check(info?.packageName == app.packageName && info.versionName == file.version) {
                                "Пакет или версия APK не совпадает с релизом"
                            }
                            ensureActive()
                            tmp to null
                        } catch (e: Exception) {
                            tmp.delete()
                            throw e
                        }
                    } else {
                        fun fetch(asset: Asset): ByteArray {
                            val bytes = ByteArrayOutputStream()
                            transfer(asset, bytes, report)
                            ensureActive()
                            return bytes.toByteArray()
                        }
                        val delta = if (candidate == null) null else try {
                            FirmwareTransfer(fetch(candidate), requireNotNull(base), file.digest, file.size)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            withContext(Dispatchers.Main) { patch = null; progress = 0 }
                            null
                        }
                        null to (delta ?: FirmwareTransfer(fetch(file), legacy = legacy))
                    }
                }
                apk = result.first
                image = result.second
                progress = 100
                launchInstaller = file.isApk
                status.finish("Загрузка завершена. Откройте Pip для установки.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                progress = null
                error = e.message ?: "Ошибка скачивания"
                status.finish(error)
            } finally {
                status.finish()
            }
        }
    }

    fun connected(state: PanelState) = state.phoneReady && state.linked && state.updateReady &&
        state.config != null && state.config.optString("ver") == fromVersion &&
        (patch == null || state.fastLink && state.config.optString("otaBase") == base) &&
        (target == null || state.pairedAddress == target)

    fun flash() {
        val bytes = image ?: return
        val state = PipService.state.value
        if (connected(state) && PipService.active?.updateFirmware(bytes, selected?.version.orEmpty()) == true) {
            writing = true
            image = null
            error = null
        } else error = "Пип занят или отключён. Проверьте подключение и повторите попытку."
    }

    fun install(settings: (Intent) -> Unit) {
        launchInstaller = false
        error = null
        val file = apk ?: return
        try {
            if (!app.packageManager.canRequestPackageInstalls()) {
                settings(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
                return
            }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
            app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            error = "Не удалось открыть установщик. Проверьте разрешение на установку приложений для Pip."
        }
    }
}

@Composable
internal fun UpdatePage(model: Updates, state: PanelState) {
    val asset = model.selected ?: return
    val apk = asset.isApk
    val progress = model.progress
    val writing = model.writing
    val locked = writing && state.progress in 0..99
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = androidx.compose.ui.platform.LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.download()
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.install { model.error = "Разрешите установку из этого источника и повторите попытку." }
    }
    LaunchedEffect(model.launchInstaller) {
        if (model.launchInstaller) lifecycle.withResumed {
            model.install { permission.launch(it) }
        }
    }
    Dialog(onDismissRequest = { if (!locked) model.close() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(when {
                    apk -> "Обновление приложения"
                    model.previous -> "Откат прошивки"
                    else -> "Обновление Пипа"
                }, style = MaterialTheme.typography.headlineMedium)
                val version = if (apk) model.installed else model.fromVersion ?: "—"
                Text("Версия $version → ${asset.version}", style = MaterialTheme.typography.titleLarge)
                if (!apk && !writing) {
                    val delta = model.patch
                    Text(if (delta != null) "Только изменения" +
                        (if (delta.size > 0) " · ${(delta.size + 1023) / 1024} КиБ" else "")
                        else if (model.legacy) "Полный образ · совместимый режим" else "Полный образ")
                    if (state.fastLink && state.config?.optInt("otaFast") == 1 && !model.legacy && progress == null)
                        TextButton(model::useFullImage) { Text("Выбрать полный образ в совместимом режиме") }
                }
                if (!apk && !writing) Text(if (model.connected(state))
                    "Пип подключён. Зарядите брелок и держите его рядом до перезагрузки."
                    else "Подключите Пипа к телефону по Bluetooth на главной странице. Затем откройте «Ещё» → «Обновления».")
                if (apk) Text("После скачивания откроется установщик Android. Если потребуется, разрешите установку из этого источника и вернитесь в Pip.")
                val percent = if (writing) state.progress else progress
                if (percent != null) {
                    Text((if (writing) "Обновление" else "Скачивание") + " · $percent%")
                    LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                model.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    writing -> Text(state.message ?: state.connection)
                    progress == null -> Button({
                        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        } else model.download()
                    }, Modifier.fillMaxWidth()) {
                        Text(if (model.previous) "Скачать предыдущую прошивку" else "Скачать обновление")
                    }
                    progress == 100 && apk -> Button({ model.launchInstaller = true }, Modifier.fillMaxWidth()) {
                        Text("Открыть установщик")
                    }
                    progress == 100 -> Button(model::flash, Modifier.fillMaxWidth(),
                        enabled = model.connected(state) && !state.savingSettings) {
                        Text(if (model.previous) "Подтвердить откат" else "Установить на Пипа")
                    }
                }
                if (writing && state.canCancelFirmware) {
                    OutlinedButton({ PipService.active?.cancelFirmware() }, Modifier.fillMaxWidth()) {
                        Text("Отменить запись")
                    }
                }
                if (!locked) OutlinedButton(model::close, Modifier.fillMaxWidth()) {
                    Text(when {
                        writing -> "Закрыть"
                        progress in 0..99 -> "Отменить скачивание"
                        model.previous -> "Отмена"
                        else -> "Отложить обновление"
                    })
                }
            }
        }
    }
}
