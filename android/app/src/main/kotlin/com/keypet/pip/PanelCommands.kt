package com.keypet.pip

import org.json.JSONObject

internal fun savePanelSetting(service: PipService, action: String, data: JSONObject) {
    when (action) {
        "display" -> {
            val brightness = data.optInt("bright", -1)
            val theme = data.optInt("theme", -1)
            if (brightness !in 10..100 || theme !in setOf(1, 3)) return
            service.save(listOf("bright $brightness", "theme $theme")) {
                it.optInt("bright") == brightness && it.optInt("theme") == theme
            }
        }
        "power" -> {
            val seconds = data.optInt("power", -1)
            if (seconds !in setOf(0, 15, 30, 60, 120, 300)) return
            service.save(listOf("power $seconds")) { it.optInt("power") == seconds }
        }
        "eco", "tapwake", "maxsave", "locksound" -> {
            if (action == "locksound" && PipService.state.value.config?.has(action) != true) return
            val enabled = data.optBoolean("value")
            val value = if (enabled) 1 else 0
            service.save(listOf("$action $value")) { it.has(action) && it.flag(action) == enabled }
        }
        "feature" -> {
            val index = data.optInt("index", -1)
            val on = data.optBoolean("value")
            if (index !in setOf(0, 1, 2, 3, 4, 6)) return
            service.save(listOf("feat $index " + if (on) 1 else 0)) {
                it.optJSONArray("feat")?.opt(index).toString() in (if (on) setOf("true", "1") else setOf("false", "0"))
            }
        }
        "privacy" -> {
            val mode = data.optInt("value", -1)
            if (mode in 0..2) service.save(listOf("privacy $mode")) { it.optInt("privacy") == mode }
        }
        "badge", "link" -> {
            val badge = action == "badge"
            val index = data.optInt("index", -1)
            if (!badge && index !in 0..3) return
            val row = data.optJSONArray("values") ?: return
            val names = listOf("first", "last", "org")
            val values = names.indices.map { row.optString(it).trim() }
            val error = fieldsError(values, if (badge) listOf(31, 31, 23) else listOf(19, 47, 199))
            if (error != null) {
                service.report(error)
                return
            }
            val command = if (badge) "name " else "link $index "
            service.save(listOf(command + values.joinToString("|"))) { reply ->
                val saved = reply.optJSONArray("links")?.optJSONArray(index)
                values.indices.all { (if (badge) reply.optString(names[it]) else saved?.optString(it)) == values[it] }
            }
        }
    }
}

private val staticCommands = setOf("dev 0", "dev 1", "auto", "meet", "feed", "play", "sleep", "wake", "rare",
    "game 0", "game 1", "game 2", "btn 0", "btn 1", "home")
private val boardApps = setOf("clock", "care", "qr", "badge", "timer", "stopwatch", "games",
    "style", "notify", "music", "camera", "recorder", "bt", "ball", "xo", "eight", "coin", "dice", "maze", "fruit", "wheel")

internal fun diagnosticCommand(command: String, state: PanelState): String? {
    if (command in staticCommands) return command
    val args = command.split(' ')
    val first = args.getOrNull(1) ?: return null
    val number = first.toIntOrNull()
    val value = args.getOrNull(2)?.toDoubleOrNull()
    val moods = state.moods.map { it.first }
    fun validValue(min: Double, max: Double) = args.size == 3 && value != null && value in min..max
    val valid = when (args[0]) {
        "open" -> args.size == 2 && first in boardApps
        "mood" -> args.size == 2 && number in moods
        "react" -> args.size == 3 && number in moods && args[2] == "3"
        "demo" -> number != null && ((number == 0 && args.size == 2) ||
            (number in 1..60 && args.drop(2).all { it.toIntOrNull() in moods }))
        "feat" -> args.size == 3 && number in 0..6 && args[2] in setOf("0", "1")
        "need" -> number in 0..4 && validValue(0.0, 1.0)
        "urge" -> number != null && number in 0 until (state.tune?.optJSONArray("urges")?.length() ?: 0) && validValue(.02, .6)
        "day" -> args.size == 2 && first.toDoubleOrNull()?.let { it in -1.0..1.0 } == true
        "annoy" -> args.size == 2 && first.toDoubleOrNull()?.let { it in 0.0..5.0 } == true
        "set" -> state.knobs.any { knob ->
            val min = knob.getOrNull(2)?.toDoubleOrNull()
            val max = knob.getOrNull(3)?.toDoubleOrNull()
            knob.firstOrNull() == first && min != null && max != null && validValue(min, max)
        }
        else -> false
    }
    return command.takeIf { valid }
}
