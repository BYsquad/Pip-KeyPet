
package com.keypet.pip

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.os.IBinder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class PanelState(
    val connection: String = "Пип не подключён",
    val devices: List<String> = emptyList(),
    val pairedAddress: String? = null,
    val scanning: Boolean = false,
    val linked: Boolean = false,
    val phoneReady: Boolean = false,
    val updateReady: Boolean = false,
    val fastLink: Boolean = false,
    val config: JSONObject? = null,
    val savingSettings: Boolean = false,
    val telemetry: JSONObject? = null,
    val tune: JSONObject? = null,
    val moods: List<Pair<Int, String>> = emptyList(),
    val knobs: List<List<String>> = emptyList(),
    val history: List<String> = emptyList(),
    val batteryCsv: String? = null,
    val message: String? = null,
    val progress: Int? = null,
    val canCancelFirmware: Boolean = false,
)

internal fun packet(op: Int, vararg values: Int): ByteArray =
    ByteBuffer.allocate(1 + 4 * values.size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(op.toByte())
        values.forEach { putInt(it) }
    }.array()

internal fun phoneClockPacket(now: Long, zone: TimeZone): ByteArray {
    val offsetMinutes = zone.getOffset(now) / 60_000
    return packet(7, (now / 1000).toInt()) +
        byteArrayOf(offsetMinutes.toByte(), (offsetMinutes shr 8).toByte())
}

internal class PanelLines(private val receive: (String) -> Unit) {
    private val buffer = java.io.ByteArrayOutputStream()
    private var overflow = false
    fun accept(bytes: ByteArray) {
        bytes.forEach { byte ->
            if (byte == 10.toByte()) {
                if (!overflow) receive(buffer.toByteArray().decodeToString().trimEnd('\r'))
                buffer.reset()
                overflow = false
            } else if (buffer.size() < 32_768 && !overflow) {
                buffer.write(byte.toInt())
            } else {
                overflow = true
            }
        }
    }
}

@SuppressLint("MissingPermission")
class PipService : Service() {
    companion object {
        const val ACTION_SCAN = "com.keypet.pip.SCAN"
        const val ACTION_CONNECT = "com.keypet.pip.CONNECT"
        private const val CANCEL_OTA = "com.keypet.pip.CANCEL_OTA"
        const val ACTION_STOP = "com.keypet.pip.STOP"
        private const val CHANNEL = "pip_link"
        private const val NOTIFICATION_ID = 11
        private val mutable = MutableStateFlow(PanelState())
        internal val state = mutable.asStateFlow()
        internal var active: PipService? = null
            private set
        internal var shutter: (() -> Unit)? = null
        internal var selectLens: ((Boolean) -> Unit)? = null
        internal var panelVisible = false
            set(value) {
                if (field == value) return
                field = value
                active?.visibilityChanged?.trySend(Unit)
            }

        internal fun savedAddress(context: Context): String? =
            context.getSharedPreferences("pip", MODE_PRIVATE).getString("address", null)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adapter by lazy { getSystemService(BluetoothManager::class.java)?.adapter }
    private val prefs by lazy { getSharedPreferences("pip", MODE_PRIVATE) }
    private var reconnect: Job? = null
    private var search: Job? = null
    private var session: PipGatt? = null
    private var transfer: JournalTransfer? = null
    private var watchdog: Job? = null
    private var lastRow = 0L
    private var configReply: CompletableDeferred<JSONObject>? = null
    private var upgrading = false
    @Volatile private var cancelRequested = false
    private var pendingVersion: Pair<String, String>? = null
    private var otaId = 0L
    private val commands = Mutex()
    private val visibilityChanged = Channel<Unit>(Channel.CONFLATED)
    private val clockChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val link = session ?: return
            if (!mutable.value.phoneReady || upgrading) return
            scope.launch {
                try {
                    sendClock(link)
                } catch (_: TimeoutCancellationException) {
                    // The GATT session closes itself on timeout and sends the clock again on reconnect.
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (session === link) report("Не удалось обновить часы Пипа")
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = this
        ContextCompat.registerReceiver(this, clockChanges, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Связь с Пипом", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, notification(mutable.value.connection))
        } catch (_: SecurityException) {
            mutable.update { it.copy(message = "Разрешите доступ к ближайшим устройствам") }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            CANCEL_OTA -> if (intent.getLongExtra("otaId", -1) == otaId) cancelFirmware()
            ACTION_STOP -> scope.launch {
                if (upgrading) return@launch
                val unlinked = mutable.value.phoneReady && runCatching {
                    checkNotNull(session).sendPhone(byteArrayOf(9))
                }.isSuccess
                prefs.edit().remove("address").apply()
                reconnect?.cancel()
                search?.cancel()
                mutable.value = PanelState(message = if (unlinked) null else "Брелок не подтвердил отключение")
                stopSelf()
            }
            ACTION_SCAN -> scan()
            ACTION_CONNECT -> intent.getStringExtra("address")?.takeIf(BluetoothAdapter::checkBluetoothAddress)?.let {
                search?.cancel()
                connect(it)
            }
            else -> savedAddress(this)?.let(::connect)
        }
        return if (savedAddress(this) != null) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(clockChanges)
        PipRecorder.active?.stopSelf()
        scope.cancel()
        session?.let { runCatching { it.close() } }
        if (active == this) active = null
        super.onDestroy()
    }

    private fun notification(status: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val state = mutable.value
        val builder = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_pip_notification)
            .setContentTitle("Pip").setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        val percent = state.progress
        if (upgrading && percent != null) {
            builder.setContentText("${state.message} · $percent%").setProgress(100, percent, false)
            if (state.canCancelFirmware) {
                val cancel = PendingIntent.getService(this, otaId.toInt(),
                    Intent(this, PipService::class.java).setAction(CANCEL_OTA).putExtra("otaId", otaId),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                builder.addAction(Notification.Action.Builder(null, "Отменить запись", cancel).build())
            }
        } else {
            val stop = PendingIntent.getService(this, 1, Intent(this, PipService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.setContentText(status).addAction(Notification.Action.Builder(null, "Отключить", stop).build())
        }
        return builder.build()
    }

    private fun refreshNotification(status: String = mutable.value.connection) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(status))
    }

    internal fun cancelFirmware() {
        if (!upgrading || !mutable.value.canCancelFirmware) return
        cancelRequested = true
        mutable.update { it.copy(canCancelFirmware = false, message = "Отменяем запись") }
        refreshNotification()
    }

    private suspend fun abortFirmware(link: PipGatt): String {
        link.sendPhone(packet(35))
        if (mutable.value.config?.has("otaErase") != true)
            return "Запись отменена. Старая прошивка не подтверждает очистку."
        report("Удаляем переданные данные")
        refreshNotification()
        repeat(90) {
            delay(400)
            when (readConfig(link).optInt("otaErase", -1)) {
                0 -> return "Запись отменена. Переданные данные удалены."
                1 -> Unit
                else -> return "Запись отменена, но Пип не смог очистить данные."
            }
        }
        return "Запись отменена. Очистка ещё не подтверждена."
    }

    private fun connection(status: String) {
        mutable.update { it.copy(connection = status) }
        refreshNotification(status)
    }

    private fun scan() {
        if (search?.isActive == true || upgrading || mutable.value.linked) return
        reconnect?.cancel()
        mutable.update { it.copy(pairedAddress = null) }
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            connection("Включите Bluetooth на телефоне")
            stopSelf()
            return
        }
        mutable.update { it.copy(devices = emptyList(), scanning = true, message = null) }
        connection("Ищем Пипа рядом")
        search = scope.launch {
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    scope.launch {
                        if (mutable.value.scanning) mutable.update {
                            it.copy(devices = (it.devices + result.device.address).distinct())
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    scope.launch { mutable.update { it.copy(message = "Ошибка поиска Bluetooth ($errorCode)") } }
                }
            }
            try {
                scanner.startScan(listOf(ScanFilter.Builder().setDeviceName("Pip").build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
                delay(14_000)
            } catch (e: SecurityException) {
                mutable.update { it.copy(message = e.message ?: "Нет доступа к Bluetooth") }
            } finally {
                runCatching { scanner.stopScan(callback) }
                mutable.update { it.copy(scanning = false) }
            }
            connection(if (mutable.value.devices.isEmpty()) "Пип не найден" else "Выберите брелок")
            if (mutable.value.devices.isEmpty()) stopSelf()
        }
    }

    private fun connect(address: String) {
        if (mutable.value.pairedAddress == address && reconnect?.isActive == true) return
        reconnect?.cancel()
        mutable.update { it.copy(pairedAddress = address, devices = emptyList(), message = null) }
        reconnect = scope.launch {
            var retry = 2_000L
            while (isActive) {
                if (adapter?.isEnabled != true) {
                    connection("Ждём включения Bluetooth")
                    delay(3_000)
                    continue
                }
                connection(if (retry == 2_000L) "Подключаем Пипа" else "Переподключаем Пипа")
                var current: PipGatt? = null
                var sync: Job? = null
                try {
                    val device = checkNotNull(adapter).getRemoteDevice(address)
                    val lines = PanelLines(::onLine)
                    val link = PipGatt(this@PipService, device) { companion, data ->
                        scope.launch {
                            if (current != null && session === current) {
                                if (companion) phoneCommand(data) else lines.accept(data)
                            }
                        }
                    }
                    current = link
                    session = link
                    link.open()
                    check(session === link)
                    prefs.edit().putString("address", address).apply()
                    mutable.update { it.copy(linked = true, updateReady = link.hasCompanion, fastLink = link.payload >= 77) }
                    connection("Пип подключён")
                    sync = launch {
                        while (isActive) {
                            if (!upgrading && transfer == null) {
                                try {
                                    commands.withLock {
                                        if (upgrading || transfer != null || session !== link) return@withLock
                                        val visible = panelVisible
                                        val cfg = mutable.value.config
                                        if (cfg?.optInt("stream") == 1 && link.streaming != visible) {
                                            link.sendPanel(if (visible) "stream 1" else "stream 0")
                                            link.streaming = visible
                                        }
                                        if (visible || cfg == null) {
                                            val fresh = readConfig(link)
                                            if (fresh.optInt("stream") == 1 && link.streaming && !panelVisible) {
                                                link.sendPanel("stream 0")
                                                link.streaming = false
                                            }
                                        }
                                    }
                                } catch (_: TimeoutCancellationException) {
                                    link.close()
                                    break
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    if (!link.disconnected.isCompleted) report(e.message)
                                }
                            }
                            withTimeoutOrNull(if (mutable.value.config == null) 3_000L else 15_000L) {
                                visibilityChanged.receive()
                            }
                        }
                    }
                    retry = 2_000L
                    if (link.hasCompanion) {
                        try {
                            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                                connection("Подтвердите код на Пипе и телефоне")
                                withTimeout(60_000) {
                                    if (device.bondState == BluetoothDevice.BOND_NONE) {
                                        check(device.createBond()) { "Не удалось начать сопряжение" }
                                    }
                                    while (device.bondState != BluetoothDevice.BOND_BONDED) {
                                        check(!link.disconnected.isCompleted) { "Связь прервалась" }
                                        delay(300)
                                    }
                                }
                            }
                            link.enablePhone()
                            sendClock(link)
                            mutable.update { it.copy(phoneReady = true) }
                            PhoneCompanion.listener?.sync()
                        } catch (e: TimeoutCancellationException) {
                            mutable.update { it.copy(message = "Сопряжение не завершилось") }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            mutable.update { it.copy(message = e.message ?: "Телефонные функции недоступны") }
                        }
                    }
                    connection("Пип подключён")
                    link.disconnected.await()
                } catch (_: TimeoutCancellationException) {
                    connection("Пип пока не отвечает")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    connection(e.message ?: "Ждём Пипа")
                } finally {
                    sync?.cancel()
                    if (session === current) {
                        session = null
                        mutable.update { it.copy(linked = false, phoneReady = false, updateReady = false, fastLink = false, config = null,
                            telemetry = null, tune = null, moods = emptyList(), knobs = emptyList(), history = emptyList()) }
                        PipRecorder.active?.stopSelf()
                        PhoneCompanion.listener?.resetLink()
                        configReply?.completeExceptionally(IllegalStateException("Связь с Пипом прервалась"))
                        finishTransfer()
                    }
                    current?.let { runCatching { it.close() } }
                }
                connection("Связь потеряна · переподключение")
                delay(retry)
                retry = (retry * 2).coerceAtMost(30_000)
            }
        }
    }

    fun send(text: String) {
        val link = session ?: return
        scope.launch {
            if (upgrading) return@launch
            try {
                commands.withLock {
                    check(session === link && !upgrading && mutable.value.linked) { "Соединение изменилось" }
                    link.sendPanel(text)
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                report(e.message ?: "Пип не подтвердил команду")
            }
        }
    }

    private var settingsError: String? = null

    internal fun save(commandsToSend: List<String>, verify: (JSONObject) -> Boolean) {
        if (upgrading || transfer != null || mutable.value.savingSettings) return
        val link = session ?: return
        mutable.update { it.copy(savingSettings = true, message = null) }
        scope.launch {
            try {
                commands.withLock {
                    check(session === link && !upgrading) { "Связь с Пипом изменилась" }
                    settingsError = null
                    commandsToSend.forEach { link.sendPanel(it) }
                    val snapshot = readConfig(link)
                    check(settingsError == null) { "Пип не сохранил настройки: $settingsError" }
                    check(verify(snapshot)) { "Пип вернул другие значения. Повторите изменение." }
                }
                report("Сохранено в Пипе")
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException && session === link) throw e
                report(if (e is TimeoutCancellationException) "Пип не подтвердил настройки вовремя"
                    else e.message ?: "Пип не подтвердил настройки")
            } finally {
                settingsError = null
                mutable.update { it.copy(savingSettings = false) }
            }
        }
    }

    private suspend fun readConfig(link: PipGatt): JSONObject {
        val result = CompletableDeferred<JSONObject>()
        configReply = result
        try {
            link.sendPanel("config")
            return withTimeout(6_000) { result.await() }
        } catch (e: TimeoutCancellationException) {
            link.close() // A late reply must not confirm a later save.
            throw e
        } finally {
            configReply = null
        }
    }

    internal fun report(message: String?) { mutable.update { it.copy(message = message) } }

    private fun finishTransfer(error: String? = null) {
        watchdog?.cancel()
        watchdog = null
        transfer = null
        if (error != null) report(error)
    }

    private fun loadJournal(kind: String) {
        val link = session ?: return
        if (transfer != null || upgrading || mutable.value.savingSettings) return
        if (mutable.value.config?.optInt("journal") != 1) {
            report("Для проверенной выгрузки обновите прошивку до 1.1.3-rc.9 или новее")
            return
        }
        val job = JournalTransfer(kind, kotlin.random.Random.nextInt(1, Int.MAX_VALUE))
        transfer = job
        if (kind == "B") mutable.update { it.copy(batteryCsv = null) }
        lastRow = android.os.SystemClock.elapsedRealtime()
        watchdog = scope.launch {
            while (transfer === job) {
                delay(1_000)
                if (android.os.SystemClock.elapsedRealtime() - lastRow > 12_000)
                    finishTransfer("Выгрузка прервалась, повторите запрос")
            }
        }
        scope.launch {
            try {
                commands.withLock {
                    if (session === link && transfer === job)
                        link.sendPanel((if (kind == "B") "bat " else "hist ") + job.id)
                }
            } catch (e: Exception) {
                if (transfer === job) finishTransfer("Не удалось запросить журнал")
                if (e is CancellationException) throw e
            }
        }
    }

    fun loadBattery() = loadJournal("B")
    fun consumeBattery() { mutable.update { it.copy(batteryCsv = null) } }
    fun loadHistory() = loadJournal("H")

    fun loadDiagnostics() {
        mutable.update { it.copy(knobs = emptyList(), moods = emptyList()) }
        send("names")
        send("tune")
    }

    private fun onLine(line: String) {
        if (line.length < 3 || !line.startsWith("@")) return
        val body = line.substring(3)
        when (line.take(2)) {
            "@C" -> json(body)?.takeIf { it.has("links") && it.has("feat") }?.let { config ->
                // The old application can still answer config for 1.5 s after FINISH.
                val firstAfterConnect = mutable.value.config == null
                mutable.update { it.copy(config = config) }
                pendingVersion?.let { (address, version) ->
                    if (firstAfterConnect && !upgrading && address == mutable.value.pairedAddress) {
                        pendingVersion = null
                        val actual = config.optString("ver")
                        if (actual == version) report("Прошивка $version установлена")
                        else mutable.update { it.copy(progress = null,
                            message = "Пип сообщил версию $actual. Ожидалась $version.") }
                    }
                }
                configReply?.complete(config)
            }
            "@S" -> json(body)?.let { data -> mutable.update { it.copy(telemetry = data) } }
            "@T" -> json(body)?.let { data -> mutable.update { it.copy(tune = data) } }
            "@E" -> {
                if (body.startsWith("journal-")) finishTransfer()
                if (mutable.value.savingSettings) {
                    settingsError = body
                    if (body.startsWith("config-")) configReply?.completeExceptionally(IllegalStateException(body))
                }
                else configReply?.completeExceptionally(IllegalStateException(body))
                report("Пип отклонил команду: $body")
            }
            "@N" -> mutable.update { it.copy(moods = body.split(',').mapIndexed { index, name -> index to name }) }
            "@K" -> {
                val row = body.split(' ')
                if (row.size == 4) mutable.update { current ->
                    val present = current.knobs.indexOfFirst { it[0] == row[0] }
                    val knobs = current.knobs.toMutableList()
                    if (present < 0) knobs.add(row) else knobs[present] = row
                    current.copy(knobs = knobs)
                }
            }
            "@J", "@H", "@B" -> {
                val job = transfer ?: return
                try {
                    if (job.accept(line)) {
                        val rows = job.rows
                        if (job.kind == "B") {
                            val csv = "seq,uptime_s,mv,percent,charging,usb,eco,screen_lit_percent\n" + rows.joinToString("\n") + "\n"
                            mutable.update { it.copy(batteryCsv = csv) }
                        } else mutable.update { it.copy(history = rows.toList()) }
                        finishTransfer("Получено строк: " + rows.size)
                    } else lastRow = android.os.SystemClock.elapsedRealtime()
                } catch (_: RuntimeException) {
                    finishTransfer("Журнал неполный, повторите выгрузку")
                }
            }
        }
    }

    private fun json(body: String): JSONObject? = runCatching { JSONObject(body) }.getOrNull()

    private suspend fun sendClock(link: PipGatt) {
        link.sendPhone(phoneClockPacket(System.currentTimeMillis(), TimeZone.getDefault()))
    }

    internal fun relay(make: (Int) -> ByteArray) {
        val current = session ?: return
        if (!mutable.value.phoneReady || upgrading) return
        scope.launch {
            if (session !== current || upgrading) return@launch
            try {
                current.sendPhone(make(minOf(current.payload, 182)))
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                if (session === current) report("Ошибка передачи данных телефону")
            }
        }
    }

    private fun phoneCommand(data: ByteArray) {
        if (!mutable.value.phoneReady || data.size != 5 || upgrading) return
        val command = data[0].toInt()
        val uid = ByteBuffer.wrap(data, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        when (command) {
            8 -> shutter?.invoke()
            11 -> if (uid in 0..1) selectLens?.invoke(uid == 1)
            12 -> if (uid in 0..2) PipRecorder.active?.command(uid) ?: relay { packet(10, 0) + byteArrayOf(0) }
            else -> PhoneCompanion.listener?.command(command, uid)
        }
    }

    private fun otaProgress(percent: Int, stage: String) {
        if (cancelRequested || (mutable.value.progress == percent && mutable.value.message == stage)) return
        mutable.update { it.copy(progress = percent, message = stage) }
        refreshNotification()
    }

    private suspend fun sendFast(link: PipGatt, file: FirmwareTransfer, id: Int) {
        val stage = if (file.delta) "Передача изменений" else "Передача прошивки"
        val burst = link.burst
        otaProgress(0, stage)
        withContext(Dispatchers.IO) {
            file.sendBlocks(id, link.payload, burst, { cancelRequested }, link::sendFragment, link::requestFast) { pct ->
                if (mutable.value.progress != pct) withContext(Dispatchers.Main.immediate) { otaProgress(pct, stage) }
            }
        }
        if (cancelRequested) return
        link.sendPhone(packet(39, id))
        val deadline = android.os.SystemClock.elapsedRealtime() + 120_000L
        while (!cancelRequested) {
            delay(400)
            if (cancelRequested) return
            val cfg = readConfig(link)
            check(cfg.optInt("otaSid") == id) { "Сеанс обновления изменился" }
            val pct = cfg.optInt("otaPct", -1)
            check(pct in 0..100) { "Не удалось восстановить прошивку. Выберите полный образ." }
            if (pct == 100) return
            otaProgress(60 + pct * 39 / 100, if (file.delta) "Восстановление и запись" else "Запись прошивки")
            check(android.os.SystemClock.elapsedRealtime() < deadline) { "Пип не завершил запись вовремя" }
        }
    }

    internal fun updateFirmware(file: FirmwareTransfer, version: String): Boolean {
        val image = file.bytes
        val link = session ?: return false
        val source = mutable.value.config?.optString("ver") ?: return false
        if (!mutable.value.phoneReady || upgrading || transfer != null || mutable.value.savingSettings) return false
        upgrading = true
        pendingVersion = null
        cancelRequested = false
        otaId = System.currentTimeMillis()
        mutable.update { it.copy(progress = 0, canCancelFirmware = true, message = "Запись прошивки") }
        refreshNotification()
        scope.launch {
            var begun = false
            var finishing = false
            try {
                commands.withLock {
                    check(session === link && mutable.value.phoneReady && transfer == null) { "Соединение изменилось" }
                    val config = readConfig(link)
                    check(config.optString("ver") == source) { "Версия Пипа изменилась. Выберите обновление заново." }
                    val fast = !file.legacy && config.optInt("otaFast") == 1 &&
                        config.optString("otaBase").length == 64 && link.payload >= 77
                    check(config.optInt("otaErase") != 1) { "Дождитесь очистки запасного слота" }
                    check(!file.delta || fast && file.base == config.optString("otaBase")) {
                        "Прошивка Пипа изменилась. Выберите обновление заново."
                    }
                    check(file.delta || image.size >= 1024 && image[0].toInt() and 255 == 0xe9 && image[12] == 9.toByte() && image[13] == 0.toByte() &&
                        image.copyOfRange(80, 87).decodeToString() == "keypet\u0000") { "GitHub вернул неподходящий образ для ESP32‑S3" }
                    if (config.optInt("stream") == 1 && link.streaming) {
                        link.sendPanel("stream 0")
                        link.streaming = false
                    }
                    if (cancelRequested) {
                        mutable.update { it.copy(progress = null, message = "Запись отменена до передачи данных") }
                        return@withLock
                    }
                    link.firmwarePriority(true)
                    connection("Обновляем Пипа")
                    val id = kotlin.random.Random.nextInt(1, Int.MAX_VALUE)
                    val staged = fast && link.requestFast(file.begin(id))
                    check(!file.delta || staged) { "Пип не принял дельту. Выберите полный образ в совместимом режиме." }
                    if (!staged) link.sendPhone(packet(32, image.size))
                    begun = true
                    if (staged) sendFast(link, file, id)
                    var offset = 0
                    while (!staged && offset < image.size && !cancelRequested) {
                        val end = minOf(image.size, offset + link.payload - 5)
                        link.sendPhone(packet(33, offset) + image.copyOfRange(offset, end))
                        offset = end
                        val progress = minOf(99, offset * 100 / image.size)
                        if (mutable.value.progress != progress) {
                            mutable.update { it.copy(progress = progress) }
                            refreshNotification()
                        }
                    }
                    if (cancelRequested) {
                        begun = false
                        val result = abortFirmware(link)
                        mutable.update { it.copy(progress = null, message = result) }
                        connection("Пип подключён")
                        return@withLock
                    }
                    mutable.update { it.copy(canCancelFirmware = false, message = "Проверка образа") }
                    refreshNotification()
                    finishing = true
                    pendingVersion = mutable.value.pairedAddress?.let { it to version }
                    link.sendPhone(packet(34))
                    report("Пип проверил образ и перезагружается")
                    mutable.update { it.copy(progress = 100) }
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                val cleanup = if (begun && !finishing) {
                    mutable.update { it.copy(canCancelFirmware = false) }
                    runCatching { abortFirmware(link) }.getOrDefault("Очистка не подтверждена.")
                } else null
                if (finishing) {
                    // A missing FINISH reply may mean the device already rebooted.
                    // Never send ABORT here. Read the actual version on reconnect.
                    link.close()
                }
                mutable.update { it.copy(progress = null, canCancelFirmware = false) }
                report(when {
                    finishing -> "Нет подтверждения установки. Проверяем версию после подключения."
                    cancelRequested -> cleanup ?: "Связь прервалась. Очистка не подтверждена."
                    else -> listOfNotNull(e.message ?: "Обновление прервалось", cleanup).joinToString(" ")
                })
                if (session === link && !link.disconnected.isCompleted) connection("Пип подключён")
            } finally {
                if (session === link) link.firmwarePriority(false)
                val reconcile = upgrading && session === link && mutable.value.progress != 100
                upgrading = false
                if (active === this@PipService) refreshNotification(mutable.value.message ?: mutable.value.connection)
                if (reconcile) {
                    visibilityChanged.trySend(Unit)
                    PhoneCompanion.listener?.sync()
                }
            }
        }
        return true
    }
}
