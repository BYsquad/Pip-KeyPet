
package com.keypet.pip

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay

private fun pipUuid(suffix: String) = UUID.fromString("50495044-4247-4b45-5950-4554000000$suffix")
private val panel = pipUuid("01")
private val panelRx = pipUuid("02")
private val panelTx = pipUuid("03")
private val companion = pipUuid("10")
private val companionRx = pipUuid("11")
private val companionTx = pipUuid("12")
private val otaData = pipUuid("13")
private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

@SuppressLint("MissingPermission")
internal class PipGatt(
    context: Context,
    device: BluetoothDevice,
    private val incoming: (Boolean, ByteArray) -> Unit,
) : AutoCloseable {
    private enum class Operation { Connected, Services, Mtu, Subscribe, Write }
    private data class Result(val operation: Operation, val status: Int, val value: Int = 0)
    private val replies = Channel<Result>(Channel.UNLIMITED)
    val disconnected = CompletableDeferred<Unit>()
    private val serial = Mutex()
    private var mtu = 23
    private var closed = false
    var streaming = true
    val payload: Int get() = (mtu - 3).coerceIn(20, 512)
    val burst: Boolean get() = gatt.getService(companion)?.getCharacteristic(otaData)
        ?.let { it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 } == true
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                replies.trySend(Result(Operation.Connected, status))
            } else if (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                disconnected.complete(Unit)
                replies.close(IllegalStateException("Связь с Пипом прервалась ($status)"))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            replies.trySend(Result(Operation.Services, status))
        }

        override fun onMtuChanged(gatt: BluetoothGatt, value: Int, status: Int) {
            replies.trySend(Result(Operation.Mtu, status, value))
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            replies.trySend(Result(Operation.Subscribe, status))
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            replies.trySend(Result(Operation.Write, status))
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            dispatch(characteristic.uuid, value)
        }

        @Deprecated("Android 12 callback")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.copyOf()?.let { dispatch(characteristic.uuid, it) }
        }

        private fun dispatch(uuid: UUID, bytes: ByteArray) {
            when (uuid) {
                panelTx -> incoming(false, bytes)
                companionTx -> incoming(true, bytes)
            }
        }
    }
    private val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        ?: error("Android не открыл Bluetooth-соединение")
    val hasCompanion: Boolean get() = gatt.getService(companion)?.getCharacteristic(companionRx) != null

    suspend fun open() = serial.withLock {
        await(Operation.Connected, 12_000)
        if (gatt.requestMtu(517)) {
            val result = await(Operation.Mtu, 6_000, allowFailure = true)
            if (result.status == BluetoothGatt.GATT_SUCCESS) mtu = result.value
        }
        check(gatt.discoverServices()) { "Не удалось запросить службы Bluetooth" }
        await(Operation.Services)
        subscribe(panel, panelTx)
    }

    suspend fun enablePhone() = serial.withLock {
        subscribe(companion, companionTx)
        write(companion, companionRx, byteArrayOf(1))
    }

    suspend fun sendPanel(text: String) = serial.withLock {
        val bytes = "$text\n".encodeToByteArray()
        require(bytes.size <= 280 && !text.contains('\r') && !text.contains('\n')) { "Недопустимая команда" }
        var offset = 0
        while (offset < bytes.size) {
            val end = (offset + payload).coerceAtMost(bytes.size)
            write(panel, panelRx, bytes.copyOfRange(offset, end))
            offset = end
        }
    }

    fun firmwarePriority(active: Boolean) {
        // A refused priority change must not interrupt an acknowledged OTA transfer.
        runCatching {
            gatt.requestConnectionPriority(if (active) BluetoothGatt.CONNECTION_PRIORITY_HIGH
                else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        }
        runCatching {
            val phy = if (active) BluetoothDevice.PHY_LE_2M_MASK else
                BluetoothDevice.PHY_LE_2M_MASK or BluetoothDevice.PHY_LE_1M_MASK
            gatt.setPreferredPhy(phy, phy, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
        }
    }

    suspend fun sendFragment(bytes: ByteArray, burst: Boolean) = serial.withLock {
        require(bytes.size <= payload)
        write(companion, if (burst) otaData else companionRx, bytes, burst)
    }

    suspend fun requestFast(bytes: ByteArray): Boolean = serial.withLock {
        require(bytes.size <= payload)
        write(companion, companionRx, bytes, allowRejection = true)
    }

    suspend fun sendPhone(bytes: ByteArray) = serial.withLock {
        require(bytes.size <= payload) { "Пакет превышает размер Bluetooth-кадра" }
        write(companion, companionRx, bytes)
    }

    private suspend fun await(operation: Operation, timeout: Long = 8_000, allowFailure: Boolean = false): Result =
        try {
            withTimeout(timeout) {
                var result: Result
                do {
                    result = replies.receive()
                } while (result.operation != operation)
                check(allowFailure || result.status == BluetoothGatt.GATT_SUCCESS) {
                    "Пип отклонил Bluetooth-операцию (" + result.status + ")"
                }
                result
            }
        } catch (e: TimeoutCancellationException) {
            close()
            throw e
        }

    private fun characteristic(service: UUID, characteristic: UUID) =
        gatt.getService(service)?.getCharacteristic(characteristic) ?: error("Служба Пипа не найдена")

    @Suppress("DEPRECATION")
    private suspend fun subscribe(service: UUID, uuid: UUID) {
        val characteristic = characteristic(service, uuid)
        val descriptor = characteristic.getDescriptor(cccd) ?: error("Подписка Пипа недоступна")
        check(gatt.setCharacteristicNotification(characteristic, true))
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
        check(started) { "Не удалось подписаться на ответы Пипа" }
        await(Operation.Subscribe)
    }

    @Suppress("DEPRECATION")
    private suspend fun write(service: UUID, uuid: UUID, bytes: ByteArray,
                              burst: Boolean = false, allowRejection: Boolean = false): Boolean {
        val characteristic = characteristic(service, uuid)
        val type = if (burst) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                   else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val started = if (Build.VERSION.SDK_INT >= 33) {
            var status = gatt.writeCharacteristic(characteristic, bytes, type)
            var retry = 0
            while (status == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY && retry++ < 5) {
                delay(5L * retry)
                status = gatt.writeCharacteristic(characteristic, bytes, type)
            }
            status == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = type
            characteristic.value = bytes
            gatt.writeCharacteristic(characteristic)
        }
        check(started) { "Запись по Bluetooth не началась" }
        val result = await(Operation.Write, allowFailure = allowRejection)
        // Only ATT_ERR_UNLIKELY is our explicit NACK. Other failures can leave the
        // remote state unknown and must not trigger a retry on the same connection.
        check(result.status == BluetoothGatt.GATT_SUCCESS || result.status == 0x0e) {
            "Ошибка записи Bluetooth (${result.status})"
        }
        return result.status == BluetoothGatt.GATT_SUCCESS
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
        replies.close()
        disconnected.complete(Unit)
    }
}
