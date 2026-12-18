package com.manjugroups.m_connect.util

/**
 * Format a stored phone number the way an Indian network dials it.
 * Idempotent: normalize(normalize(x)) == normalize(x).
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
        digits.length in 12..13 && digits.startsWith("91") &&
            isTollFree(digits.drop(2)) -> digits.drop(2)
        else -> null
    }

    private fun isTollFree(digits: String): Boolean =
        (digits.startsWith("1800") || digits.startsWith("1860")) && digits.length in 10..11
}
