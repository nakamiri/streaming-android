package com.reaream.app.ui.stream

/** The bitrate to apply once the user is done typing, or null when the field holds no number. */
internal fun committedBitrateKbps(text: String, limits: IntRange): Int? {
    if (text.isEmpty() || !text.all { it.isDigit() }) return null
    // Digits that overflow Int are still a number above the maximum.
    return text.toIntOrNull()?.coerceIn(limits) ?: limits.last
}
