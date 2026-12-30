package com.keypet.pip

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FirmwareTransferTest {
    private val source = "01".repeat(32)
    private val target = "02".repeat(32)
    private val patch = ByteBuffer.allocate(4103).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xfccdde10.toInt()).put(ByteArray(32) { 1 }).putInt(15000).putInt(13000).array()

    @Test fun deltaNeedsExactSourceAndTargetEvenForRollback() {
        val image = PipReleases.Asset("v1.0", "keypet-c.bin", 15000, "sha256:$target")
        val diff = PipReleases.Asset("v2.0", "pip-$source-$target.delta", 4103, "sha256:$source")
        val files = listOf(image, diff)
        assertEquals(diff, PipReleases.delta(files, image, source))
        assertEquals(diff.copy(size = -1), PipReleases.delta(listOf(diff.copy(size = -1)), image, source))
        assertNull(PipReleases.delta(files, image, target))
        assertNull(PipReleases.delta(files, image.copy(digest = null), source))
        assertNull(PipReleases.delta(listOf(diff.copy(digest = null)), image, source))
        assertNull(PipReleases.delta(listOf(diff.copy(size = 15000)), image, source))
        assertNull(PipReleases.select(files, "1.0", false))
        assertEquals(image, PipReleases.select(files, "2.0", false, previous = true))
    }

    @Test fun checkedHeaderBindsWireAndOutput() {
        val delta = FirmwareTransfer(patch, source, "sha256:$target", 15000)
        val begin = delta.begin(99)
        assertEquals(77, begin.size)
        assertArrayEquals(packet(36, 99, patch.size, 15000), begin.copyOfRange(0, 13))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(patch), begin.copyOfRange(13, 45))
        assertArrayEquals(ByteArray(32) { 2 }, begin.copyOfRange(45, 77))
        assertThrows(IllegalStateException::class.java) { FirmwareTransfer(patch, target, target) }
        assertThrows(IllegalStateException::class.java) { FirmwareTransfer(patch, source, target, 14000) }
        assertThrows(IllegalStateException::class.java) { FirmwareTransfer(patch.copyOf(64), source, target) }
        val full = FirmwareTransfer(ByteArray(15000)).begin(23)
        assertArrayEquals(packet(36, 23, 15000, 15000), full.copyOfRange(0, 13))
        assertArrayEquals(full.copyOfRange(13, 45), full.copyOfRange(45, 77))
    }

    @Test fun rejectedBlockRewindsAndUsesAcknowledgedWrites() = runBlocking {
        val result = ByteArray(patch.size)
        var attempt = 0
        var position = 0
        val progress = mutableListOf<Int>()
        FirmwareTransfer(patch, source, target).sendBlocks(7, 244, true, { false }, { data, burst ->
            assertEquals(attempt == 0, burst)
            assertTrue(data.size in 10..244)
            assertArrayEquals(packet(37, 7, position), data.copyOfRange(0, 9))
            data.copyInto(result, position, 9)
            position += data.size - 9
        }, { barrier ->
            val start = if (attempt < 2) 0 else 4096
            val end = if (attempt < 2) 4096 else patch.size
            assertEquals(end, position)
            val crc = CRC32().apply { update(result, start, end - start) }.value.toInt()
            assertArrayEquals(packet(38, 7, end, crc), barrier)
            if (attempt == 0) position = 0
            attempt++ != 0
        }, { progress.add(it) })
        assertEquals(3, attempt)
        assertEquals(listOf(59, 60), progress)
        assertArrayEquals(patch, result)
    }

    @Test fun cancelStopsAfterCurrentFragment() = runBlocking {
        var sent = 0
        FirmwareTransfer(patch).sendBlocks(7, 182, false, { sent > 0 },
            { _, _ -> sent++ }, { error("Блок не завершён") }, { fail() })
        assertEquals(1, sent)
    }

    @Test fun retriesAreBounded() {
        var attempts = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                FirmwareTransfer(patch).sendBlocks(7, 244, true, { false },
                    { _, _ -> }, { attempts++; false }, { fail() })
            }
        }
        assertEquals(3, attempts)
    }
}
