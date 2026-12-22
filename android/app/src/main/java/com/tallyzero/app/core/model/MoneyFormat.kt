package com.tallyzero.app.core.model

/**
 * Pure integer-cent formatting and parsing utilities.
 * Floating-point types (Double / Float) are never used for money anywhere in TallyZero.
 */
object MoneyFormat {

    /**
     * Formats integer cents as USD currency, e.g.:
     *   0L       -> "$0.00"
     *   123456L  -> "$1,234.56"
     *   -4210L   -> "-$42.10"
     *   -5L      -> "-$0.05"
     */
    fun formatCents(cents: Long): String {
        val negative = cents < 0L
        // Use negative-safe integer arithmetic so even Long.MIN_VALUE cannot overflow.
        val dollars = if (negative) -(cents / 100L) else (cents / 100L)
        val remCents = if (negative) -(cents % 100L) else (cents % 100L)

        val dollarsStr = addThousandsSeparators(dollars.toString())
        val centsStr = if (remCents < 10L) "0$remCents" else remCents.toString()
        return if (negative) "-$$dollarsStr.$centsStr" else "$$dollarsStr.$centsStr"
    }

    /**
     * Formats integer cents for editing inside a numeric text field (no "$" or commas), e.g.:
     *   123456L -> "1234.56"
     *   -4210L  -> "-42.10"
     *   0L      -> "0.00"
     */
    fun formatCentsForInput(cents: Long): String {
        val negative = cents < 0L
        val dollars = if (negative) -(cents / 100L) else (cents / 100L)
        val remCents = if (negative) -(cents % 100L) else (cents % 100L)
        val centsStr = if (remCents < 10L) "0$remCents" else remCents.toString()
        return if (negative) "-$dollars.$centsStr" else "$dollars.$centsStr"
    }

    /**
     * Strictly parses a dollar string into exact integer cents without using Double/Float.
     *
     * Accepted examples:
     *   "1234.56"   -> 123456L
     *   "$1,234.56" -> 123456L
     *   "-45.5"     -> -4550L
     *   "-$0.05"    -> -5L
     *   "100"       -> 10000L
     *   ".50"       -> 50L
     *
     * Returns null for empty, malformed, >2 decimal places, or overflowing inputs.
     */
    fun parseDollarsToCents(input: String): Long? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        var idx = 0
        var negative = false

        // Allow optional leading sign before or after '$' (e.g. "-$10.00" or "$-10.00")
        if (trimmed[idx] == '-' || trimmed[idx] == '+') {
            negative = trimmed[idx] == '-'
            idx++
        }
        while (idx < trimmed.length && trimmed[idx] == ' ') idx++
        if (idx < trimmed.length && trimmed[idx] == '$') {
            idx++
        }
        while (idx < trimmed.length && trimmed[idx] == ' ') idx++
        if (idx < trimmed.length && (trimmed[idx] == '-' || trimmed[idx] == '+')) {
            if (negative) return null // Reject "--5" or "-$-5"
            negative = trimmed[idx] == '-'
            idx++
        }

        val body = trimmed.substring(idx).replace(",", "")
        if (body.isEmpty()) return null

        val dotIndex = body.indexOf('.')
        if (dotIndex != -1 && body.indexOf('.', dotIndex + 1) != -1) {
            return null // Multiple decimal points
        }

        val wholePart = if (dotIndex == -1) body else body.substring(0, dotIndex)
        val fracPart = if (dotIndex == -1) "" else body.substring(dotIndex + 1)

        if (wholePart.isEmpty() && fracPart.isEmpty()) return null
        if (fracPart.length > 2) return null
        if (!wholePart.all { it in '0'..'9' }) return null
        if (!fracPart.all { it in '0'..'9' }) return null

        val dollars = if (wholePart.isEmpty()) 0L else wholePart.toLongOrNull() ?: return null
        val cents = when (fracPart.length) {
            0 -> 0L
            1 -> (fracPart[0] - '0') * 10L
            2 -> (fracPart[0] - '0') * 10L + (fracPart[1] - '0')
            else -> return null
        }

        if (dollars > (Long.MAX_VALUE - cents) / 100L) return null
        val total = dollars * 100L + cents
        return if (negative) -total else total
    }

    /**
     * Formats integer cents for ATM-style text fields (e.g. 0 -> "0.00", 1234 -> "12.34", -50 -> "-0.50").
     */
    fun formatAtmCents(cents: Long): String {
        val negative = cents < 0L
        val absCents = if (cents == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(cents)
        val whole = absCents / 100L
        val frac = absCents % 100L
        val fracStr = if (frac < 10L) "0$frac" else frac.toString()
        val sign = if (negative) "-" else ""
        return "$sign$whole.$fracStr"
    }

    /**
     * Applies an ATM-style right-to-left digit edit or a pasted dollar string (e.g. "45.50", "$1,200.5").
     * Uses pure Long integer cents — never floats.
     */
    fun applyAtmInput(
        previousText: String,
        newText: String,
        allowNegative: Boolean = false,
    ): Long {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return 0L

        val isPaste = (trimmed.length - previousText.length) >= 2 &&
            (trimmed.contains('.') || trimmed.contains('$') || trimmed.contains(','))
        if (isPaste) {
            val parsed = parseDollarsToCents(trimmed)
            if (parsed != null) {
                return if (!allowNegative && parsed < 0L) -parsed else parsed
            }
        }

        val isNeg = allowNegative && trimmed.contains('-') && !trimmed.endsWith('+')
        val digitsOnly = buildString {
            for (ch in trimmed) {
                if (ch in '0'..'9') append(ch)
            }
        }.trimStart('0').take(13)

        if (digitsOnly.isEmpty()) return 0L
        val absCents = digitsOnly.toLongOrNull() ?: return 0L
        return if (isNeg) -absCents else absCents
    }

    private fun addThousandsSeparators(digits: String): String {
        val len = digits.length
        if (len <= 3) return digits
        val sb = StringBuilder(len + (len - 1) / 3)
        val firstGroup = len % 3
        var pos = 0
        if (firstGroup > 0) {
            sb.append(digits, 0, firstGroup)
            pos = firstGroup
        }
        while (pos < len) {
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(digits, pos, pos + 3)
            pos += 3
        }
        return sb.toString()
    }
}
