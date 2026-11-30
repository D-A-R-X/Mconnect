package com.manjugroups.m_connect.ui.hr

import kotlin.math.floor

/** Presentation only: the server's refusal and numeric policy are unchanged. */
internal object PermissionLimitMessage {
    private const val NUMBER = "([0-9]+(?:\\.[0-9]+)?)"
    private val monthlyHours = Regex(
        "Monthly permission limit \\($NUMBER hours?\\) exceeded\\. You have used ${NUMBER}h of ${NUMBER}h\\. Please apply for leave instead\\.",
    )

    fun rewrite(message: String): String? {
        val match = monthlyHours.matchEntire(message) ?: return null
        val announced = match.groupValues[1].toDoubleOrNull() ?: return null
        val used = match.groupValues[2].toDoubleOrNull() ?: return null
        val limit = match.groupValues[3].toDoubleOrNull() ?: return null
        if (!announced.isFinite() || !used.isFinite() || !limit.isFinite() || announced != limit) return null
        val usedMinutes = displayMinutes(used) ?: return null
        val limitMinutes = displayMinutes(limit) ?: return null
        val usage = "Used: ${duration(usedMinutes)} of ${duration(limitMinutes)}."
        if (used >= limit) {
            return "Monthly permission limit reached. $usage Please apply for leave instead."
        }
        // Floor remaining time: display rounding must not promise an extra minute.
        val remainingMinutes = floor((limit - used) * 60.0 + 0.0000001)
        if (!remainingMinutes.isFinite() || remainingMinutes >= Long.MAX_VALUE.toDouble()) return null
        val remaining = if (remainingMinutes < 1) "less than 1 min" else duration(remainingMinutes.toLong())
        val advice = if (remainingMinutes < 1) "Please apply for leave instead."
            else "Choose a shorter duration or apply for leave."
        return "This request exceeds your monthly permission limit. $usage Remaining: $remaining. $advice"
    }

    private fun displayMinutes(hours: Double): Long? {
        val minutes = floor(hours * 60.0 + 0.5)
        return if (hours < 0 || !minutes.isFinite() || minutes >= Long.MAX_VALUE.toDouble()) null else minutes.toLong()
    }

    private fun duration(minutes: Long): String {
        val hours = minutes / 60
        val rest = minutes % 60
        return when {
            hours == 0L -> "$rest min"
            rest == 0L -> "$hours hr"
            else -> "$hours hr $rest min"
        }
    }
}
