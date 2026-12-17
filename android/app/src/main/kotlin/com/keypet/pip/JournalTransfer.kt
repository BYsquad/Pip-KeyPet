package com.keypet.pip

/** One bounded snapshot. The checksum covers complete ASCII records including LF. */
internal class JournalTransfer(val kind: String, val id: Int) {
    private var expected = -1
    private var hash = 2166136261L
    private var previous: Long? = null
    val rows = mutableListOf<String>()
    private val limit = if (kind == "B") 1024 else 1440

    fun accept(line: String): Boolean {
        if (line.startsWith("@J ")) {
            val parts = line.split(' ')
            check(parts.size in 4..5 && parts[1] == kind && parts[2] == id.toString())
            if (parts[3] == "end") {
                check(rows.size == expected && parts[4].toLong() == hash)
                return true
            }
            check(expected < 0 && parts.size == 4)
            expected = parts[3].toInt()
            check(expected in 0..limit)
            return false
        }
        check(line.startsWith("@$kind "))
        val body = line.substring(3)
        check(rows.size < expected)
        val fields = body.split(' ').map(String::toLong)
        check(fields.size == if (kind == "B") 6 else 11)
        for (c in "$line\n") hash = ((hash xor c.code.toLong()) * 16777619L) and 0xffffffffL
        if (kind == "B") {
            previous?.let { check(fields[0] == ((it + 1) and 0xffffffffL)) }
            previous = fields[0]
            val mask = fields[4]
            rows += (fields.take(4) + listOf(mask and 1, mask shr 1 and 1, mask shr 2 and 1, fields[5])).joinToString(",")
        } else rows += body
        return false
    }
}
