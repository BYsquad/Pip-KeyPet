package com.keypet.pip

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32

internal class FirmwareTransfer(
    val bytes: ByteArray,
    val base: String? = null,
    private val targetDigest: String? = null,
    private val targetSize: Int = -1,
    val legacy: Boolean = false,
) {
    val delta get() = base != null
    private val wireHash = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(value: String): ByteArray {
        require(value.matches(Regex("[0-9a-f]{64}")))
        return ByteArray(32) { value.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    private val imageHash = if (delta) hex(requireNotNull(targetDigest).removePrefix("sha256:")) else wireHash
    private val output = if (delta) {
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        check(bytes.size in 65..1_048_576 && header.int == 0xfccdde10.toInt() &&
            bytes.copyOfRange(4, 36).contentEquals(hex(requireNotNull(base))) &&
            header.getInt(40) in 1024..4_194_304) { "Дельта не подходит к установленной прошивке" }
        header.getInt(36).also {
            check(it in 1024..4_194_304 && it > bytes.size && (targetSize == -1 || targetSize == it)) {
                "Размер прошивки не совпадает с релизом"
            }
        }
    } else bytes.size

    fun begin(id: Int) = packet(36, id, bytes.size, output) + wireHash + imageHash

    // Completion of a no-response write means local backpressure only.
    // The following acknowledged CRC barrier commits the whole block in PSRAM.
    suspend fun sendBlocks(
        id: Int, payload: Int, burst: Boolean, cancelled: () -> Boolean,
        fragment: suspend (ByteArray, Boolean) -> Unit, confirm: suspend (ByteArray) -> Boolean,
        progress: suspend (Int) -> Unit,
    ) {
        require(id > 0 && payload >= 77)
        var fast = burst
        for (start in bytes.indices step 4096) {
            val end = minOf(start + 4096, bytes.size)
            val crc = CRC32().apply { update(bytes, start, end - start) }.value.toInt()
            var attempts = 0
            while (true) {
                var offset = start
                while (offset < end) {
                    if (cancelled()) return
                    val count = minOf(end - offset, payload - 9)
                    val chunk = ByteBuffer.allocate(count + 9).order(ByteOrder.LITTLE_ENDIAN)
                        .put(37.toByte()).putInt(id).putInt(offset).put(bytes, offset, count).array()
                    fragment(chunk, fast)
                    offset += count
                }
                if (cancelled()) return
                if (confirm(packet(38, id, end, crc))) break
                check(++attempts < 3) { "Пип не подтвердил блок прошивки" }
                fast = false
            }
            progress(end * 60 / bytes.size)
        }
    }
}
