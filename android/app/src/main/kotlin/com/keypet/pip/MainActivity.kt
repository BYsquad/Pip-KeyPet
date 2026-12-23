package com.keypet.pip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.camera.core.CameraSelector
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val appVersion by lazy { packageManager.getPackageInfo(packageName, 0).versionName }
    private var releases by mutableStateOf<JSONArray?>(null)
    private var releaseBusy by mutableStateOf(false)
    private var releaseError by mutableStateOf<String?>(null)
    private var requestedAction: String? = null
    private var showCamera by mutableStateOf(false)
    private var lens by mutableIntStateOf(CameraSelector.LENS_FACING_BACK)
    private var appTheme by mutableStateOf("system")
    private val cameraSelection: (Boolean) -> Unit = { front ->
        lens = if (front) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        openCamera()
    }
    private var cameraControls: CameraControls? = null
    private var cameraStatus by mutableStateOf<JSONObject?>(null)
    private var permissionMessage by mutableStateOf<String?>(null)
    private var notificationAccess by mutableStateOf(false)
    private var pushBusy by mutableStateOf(false)
    private var pushEnabled by mutableStateOf(false)
    private var pushFeedback by mutableStateOf("")
    private var pendingPush: Pair<String, String>? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = requestedAction
        requestedAction = null
        if (hasBluetooth() && action != null) {
            permissionMessage = null
            startLink(action)
        } else permissionMessage = "Для поиска Пипа разрешите доступ к ближайшим устройствам в настройках Android."
    }
    private val camera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) showCamera = true
        else permissionMessage = "Разрешите доступ к камере в настройках Android."
    }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) armRecorder()
        else permissionMessage = "Для диктофона разрешите доступ к микрофону."
    }
    private val pushPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val credentials = pendingPush
        pendingPush = null
        if (allowed && credentials != null) enablePush(credentials)
        else pushFeedback = "Разрешите уведомления в настройках Android"
    }
    private val csv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) exportCsv(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pushEnabled = PipPush.enabled(this)
        applyTheme(getPreferences(MODE_PRIVATE).getString("theme", "system") ?: "system")
        setContent {
            val state by PipService.state.collectAsStateWithLifecycle()
            val recorder by PipRecorder.status.collectAsStateWithLifecycle()
            val dark = appTheme == "dark" || (appTheme == "system" && androidx.compose.foundation.isSystemInDarkTheme())
            val stableData = remember(state.moods, state.knobs, state.history) {
                Triple(JSONArray(state.moods.map { JSONArray(listOf(it.first, it.second)) }),
                    JSONArray(state.knobs.map { JSONArray(it) }), JSONArray(state.history))
            }
            val snapshot = JSONObject().apply {
                put("connection", state.connection)
                put("devices", JSONArray(state.devices))
                put("paired", state.pairedAddress != null)
                put("device", state.pairedAddress)
                put("scanning", state.scanning)
                put("linked", state.linked)
                put("phoneReady", state.phoneReady)
                put("updateReady", state.updateReady)
                put("config", state.config)
                put("savingSettings", state.savingSettings)
                put("appTheme", appTheme)
                put("appVersion", appVersion)
                put("releases", releases)
                put("releaseBusy", releaseBusy)
                put("releaseError", releaseError)
                put("recorder", recorder)
                put("telemetry", state.telemetry)
                put("tune", state.tune)
                put("moods", stableData.first)
                put("knobs", stableData.second)
                put("history", stableData.third)
                put("hasCsv", state.batteryCsv != null)
                put("message", permissionMessage ?: state.message)
                put("progress", state.progress ?: JSONObject.NULL)
                put("notificationAccess", notificationAccess)
                put("pushEnabled", pushEnabled)
                put("pushBusy", pushBusy)
                put("pushAddress", PipPush.address(this@MainActivity))
                put("pushFeedback", pushFeedback)
                put("camera", if (showCamera) cameraStatus ?: JSONObject() else JSONObject.NULL)
            }
            Column(Modifier.fillMaxSize().background(if (dark) Color(0xFF171311) else Color(0xFFF9F5EC)).safeDrawingPadding()) {
                if (showCamera) PipCamera(Modifier.fillMaxWidth().weight(1.6f), lens, { lens = it }) { controls ->
                    cameraControls = controls
                    val next = JSONObject().put("status", controls.status)
                        .put("canFlip", controls.canFlip).put("canCapture", controls.canCapture)
                    if (cameraStatus?.toString() != next.toString()) cameraStatus = next
                }
                RustPanel(snapshot, dark, ::dispatch, Modifier.fillMaxWidth().weight(1f))
            }
        }
        if (PipService.savedAddress(this) != null && PipService.active == null && hasBluetooth()) startLink(null)
    }

    override fun onStart() {
        super.onStart()
        PipService.panelVisible = true
    }

    override fun onStop() {
        PipService.panelVisible = false
        super.onStop()
    }

    override fun onPause() {
        if (PipService.selectLens === cameraSelection) PipService.selectLens = null
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        PipService.selectLens = cameraSelection
        applyTheme(appTheme)
        if (hasBluetooth()) permissionMessage = null
        notificationAccess = getSystemService(android.app.NotificationManager::class.java)
            .isNotificationListenerAccessGranted(android.content.ComponentName(this, PhoneCompanion::class.java))
    }

    private fun applyTheme(mode: String) {
        appTheme = mode
        val transparent = android.graphics.Color.TRANSPARENT
        val style = SystemBarStyle.auto(transparent, transparent) { resources ->
            mode == "dark" || (mode == "system" &&
                resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) showCamera = true
        else camera.launch(Manifest.permission.CAMERA)
    }

    private fun armRecorder() {
        if (!PipService.state.value.phoneReady) return
        runCatching { startForegroundService(Intent(this, PipRecorder::class.java)) }
            .onFailure { permissionMessage = "Не удалось включить диктофон." }
    }

    private fun closeCamera() {
        showCamera = false
        cameraControls = null
        cameraStatus = null
    }

    private fun dispatch(payload: JSONObject) {
        val state = PipService.state.value
        val service = PipService.active
        when (val action = payload.optString("action")) {
            "scan" -> askBluetooth(PipService.ACTION_SCAN)
            "connect" -> payload.optString("address").takeIf { it in state.devices }?.let {
                startLink(PipService.ACTION_CONNECT, it)
            }
            "disconnect" -> if (state.progress == null || state.progress == 100) startLink(PipService.ACTION_STOP)
            "notificationAccess" -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "camera" -> openCamera()
            "theme" -> payload.optString("mode").takeIf { it in setOf("light", "dark", "system") }?.let {
                getPreferences(MODE_PRIVATE).edit().putString("theme", it).apply()
                applyTheme(it)
            }
            "armRecorder" -> if (state.phoneReady && PipRecorder.active == null) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) armRecorder()
                else microphone.launch(Manifest.permission.RECORD_AUDIO)
            }
            "disarmRecorder" -> PipRecorder.active?.stopSelf()
            "closeCamera" -> closeCamera()
            "flipCamera" -> cameraControls?.flip?.invoke()
            "capture" -> cameraControls?.capture?.invoke()
            "checkUpdates" -> checkUpdates()
            "downloadUpdate", "installFirmware" -> {
                val asset = PipReleases.find(releases, payload.optString("tag"), payload.optString("asset")) ?: return
                if (action == "downloadUpdate" && asset.isApk) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(asset.url))) }
                        .onFailure { releaseError = "На телефоне нет браузера для загрузки APK" }
                } else if (action == "installFirmware" && !asset.isApk && state.phoneReady) {
                    service?.updateFirmware(asset)
                }
            }
            "exportCsv" -> if (state.batteryCsv != null) csv.launch("pip-battery.csv")
            "loadBattery" -> if (state.linked) service?.loadBattery()
            "clearBattery" -> if (state.linked) service?.send("bat clear")
            "loadDiagnostics" -> if (state.linked) service?.loadDiagnostics()
            "loadHistory" -> if (state.linked) service?.loadHistory()
            "openGame" -> if (state.linked && !state.savingSettings) {
                val id = payload.optString("id")
                if (id == "fruit" || id == "wheel") service?.send("open " + id)
            }
            "diagnostic" -> if (state.linked && !state.savingSettings) diagnosticCommand(payload.optString("command"), state)?.let { service?.send(it) }
            "display", "power", "eco", "maxsave", "tapwake", "feature", "privacy", "badge", "link" -> if (state.linked && service != null && !state.savingSettings)
                savePanelSetting(service, action, payload)
            "enablePush" -> if (!pushEnabled && !pushBusy && pendingPush == null) {
                val credentials = payload.optString("server").trim() to payload.optString("secret").trim()
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    pendingPush = credentials
                    pushPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else enablePush(credentials)
            }
            "testPush" -> pushAction("Тест отправлен в очередь шлюза") { PipPush.test(this) }
            "disablePush" -> pushAction("Push-уведомления выключены") { PipPush.disable(this) }
        }
    }

    private fun checkUpdates() {
        if (releaseBusy) return
        releaseBusy = true
        releaseError = null
        lifecycleScope.launch {
            try {
                releases = withContext(Dispatchers.IO) { PipReleases.load() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                releaseError = e.message ?: "Не удалось получить релизы GitHub"
            } finally {
                releaseBusy = false
            }
        }
    }

    private fun enablePush(credentials: Pair<String, String>) = pushAction("Push-уведомления включены") {
        PipPush.enable(this, credentials.first, credentials.second)
    }

    private fun pushAction(success: String, action: suspend () -> Unit) {
        if (pushBusy) return
        pushBusy = true
        lifecycleScope.launch {
            try {
                action()
                pushFeedback = success
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pushFeedback = e.message ?: "Не удалось связаться со шлюзом"
            } finally {
                pushEnabled = PipPush.enabled(this@MainActivity)
                pushBusy = false
            }
        }
    }
    private fun hasBluetooth() = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askBluetooth(action: String) {
        if (hasBluetooth()) {
            startLink(action)
        } else {
            if (permissionMessage != null && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_SCAN) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                return
            }
            requestedAction = action
            val wanted = mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
            permissions.launch(wanted.toTypedArray())
        }
    }

    private fun startLink(action: String?, address: String? = null) {
        if (PipService.active == null && action == PipService.ACTION_STOP) return
        val intent = Intent(this, PipService::class.java).setAction(action)
        if (address != null) intent.putExtra("address", address)
        startForegroundService(intent)
    }

    private fun exportCsv(uri: Uri) {
        val text = PipService.state.value.batteryCsv ?: return
        val result = runCatching { checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(text) } }
        if (result.isSuccess) {
            PipService.active?.consumeBattery()
            PipService.active?.report("CSV сохранён")
        } else PipService.active?.report("Не удалось записать CSV")
    }
}
