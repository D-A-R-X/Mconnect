package com.manjugroups.m_connect.ui.telecaller.mywork

/*
 * Number parsing for the My Work keypad (ported from Airix calls/CallSecurity.kt
 * DialerNumberInput and util/IndianDialNumber). Kept local to My Work so the
 * MMS dialer and other screens are untouched.
 */

/** Typed / pasted keypad text → digits. Mixed text is rejected rather than dialed differently. */
object DialerNumberInput {
    fun parse(raw: String?): String? {
        val text = raw?.trim()?.removePrefix("tel:") ?: return null
        if (text.isEmpty() || text.any { it !in "0123456789+()-. \t\r\n" }) return null
        if (text.count { it == '+' } > 1 || ('+' in text && !text.startsWith('+'))) return null
        val digits = IndianDialNumber.normalize(text).filter { it in '0'..'9' }
        return digits.takeIf { it.length in 10..15 }
    }
}

/**
 * A stored phone number the way an Indian network dials it (web dialer
 * normalizer): +91 / 91 / 0091 dropped; 10-digit mobiles unchanged; 10-digit
 * landlines get the 0 trunk prefix; toll-free kept; anything else untouched.
 * Idempotent.
 */
object IndianDialNumber {
    fun normalize(raw: String?): String {
        val input = raw?.trim().orEmpty()
        val digits = input.filter { it.isDigit() }
        if (digits.isEmpty()) return input
        if (isTollFree(digits)) return digits
        val national = nationalPart(digits) ?: return input
        if (isTollFree(national)) return national
        return when {
            national.length == 11 && national[0] == '0' && national[1] != '0' -> national
            national.length == 10 && national[0] in '6'..'9' -> national
            national.length == 10 && national[0] in '1'..'5' -> "0$national"
            else -> input
        }
    }

    private fun nationalPart(digits: String): String? = when {
        digits.length == 14 && digits.startsWith("0091") -> digits.drop(4)
        digits.length == 12 && digits.startsWith("91") -> digits.drop(2)
        digits.length == 13 && digits.startsWith("091") -> digits.drop(3)
        digits.length == 13 && digits.startsWith("910") -> digits.drop(2)
        digits.length == 10 || digits.length == 11 -> digits
        digits.length in 12..13 && digits.startsWith("91") && isTollFree(digits.drop(2)) -> digits.drop(2)
        else -> null
    }

    private fun isTollFree(digits: String): Boolean =
        (digits.startsWith("1800") || digits.startsWith("1860")) && digits.length in 10..11
}
