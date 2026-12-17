
package com.keypet.pip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class PipProtocolTest {
    @Test fun journalRejectsShortOrCorruptedTransfers() {
        val line = "@B 42 100 3800 75 5 80"
        val hash = "$line\n".fold(2166136261L) { h, ch -> ((h xor ch.code.toLong()) * 16777619) and 0xffffffffL }
        val end = "@J B 7 end $hash"
        val j = JournalTransfer("B", 7)
        assertEquals(false, j.accept("@J B 7 1"))
        assertEquals(true, runCatching { j.accept(end) }.isFailure)
        j.accept(line)
        assertEquals(true, runCatching { j.accept("@J B 7 end 0") }.isFailure)
        assertEquals(true, j.accept(end))
        assertEquals("42,100,3800,75,1,0,1,80", j.rows.single())
    }

    @Test fun journalRequiresMatchingIdAndContinuousSequence() {
        val j = JournalTransfer("B", 8)
        assertEquals(true, runCatching { j.accept("@J B 9 2") }.isFailure)
        j.accept("@J B 8 2")
        j.accept("@B 10 100 3800 75 0 0")
        assertEquals(true, runCatching { j.accept("@B 12 200 3800 75 0 0") }.isFailure)
    }

    @Test fun parsesUtf8SplitByBluetoothPackets() {
        val lines = mutableListOf<String>()
        val parser = PanelLines { lines += it }
        "@S Пип\r\n@C {}\n".encodeToByteArray().forEach { parser.accept(byteArrayOf(it)) }
        assertEquals(listOf("@S Пип", "@C {}"), lines)
    }

    @Test fun skipsOversizedLineAndStartsAgainAtNewline() {
        val lines = mutableListOf<String>()
        val parser = PanelLines { lines += it }
        parser.accept(ByteArray(33_000) { 'x'.code.toByte() })
        parser.accept("\n@C {}\n".encodeToByteArray())
        assertEquals(listOf("@C {}"), lines)
    }

    @Test fun truncatesFieldsOnCodePointBoundariesAndReservesTerminators() {
        val frame = textFields(byteArrayOf(2, 1), 9, "Пип" to 4, "💫ok" to 9, "ещё" to 9)
        assertArrayEquals(byteArrayOf(2, 1) + "Пи\u0000\u0000\u0000".encodeToByteArray(), frame)
        assertArrayEquals(byteArrayOf(33, 0x78, 0x56, 0x34, 0x12), packet(33, 0x12345678))
    }

    @Test fun pushGatewayRequiresCleanHttpsOrigin() {
        assertEquals("https://pip.example.test:8443/panel", PipPush.normalize("https://pip.example.test:8443/panel/"))
        listOf("http://pip.example.test", "https://user@pip.example.test", "https://pip.example.test/?token=abc",
            "https://pip.example.test/#fragment").forEach { input ->
            assertNotNull(runCatching { PipPush.normalize(input) }.exceptionOrNull())
        }
    }

    @Test fun phoneClockUsesUtcSecondsAndTheOffsetAtThatInstant() {
        val zone = java.util.TimeZone.getTimeZone("America/St_Johns")
        val winter = 1_767_225_600L
        val summer = 1_782_864_000L
        assertArrayEquals(packet(7, winter.toInt()) + byteArrayOf(46, -1), phoneClockPacket(winter * 1000, zone))
        assertArrayEquals(packet(7, summer.toInt()) + byteArrayOf(106, -1), phoneClockPacket(summer * 1000, zone))
    }

    @Test fun validatesProfileLimitsInUtf8() {
        assertNull(fieldsError(listOf("Пип"), listOf(6)))
        assertNotNull(fieldsError(listOf("Пип"), listOf(5)))
        assertNotNull(fieldsError(listOf("Пи|п"), listOf(20)))
    }
}
