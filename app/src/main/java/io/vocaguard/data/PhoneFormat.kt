package io.vocaguard.data

/**
 * Caller numbers arrive from the server as bare international digits
 * ("972543532522"). Dialed as-is from an Israeli SIM that is not a valid number,
 * so "call back" must add the "+" (or use the local 0… form).
 */
object PhoneFormat {

    private fun digits(number: String) = number.filter { it.isDigit() }

    /** A number the phone's dialer can call: "+972…", local "0…", or as given. */
    fun dialable(number: String): String {
        val trimmed = number.trim()
        if (trimmed.startsWith("+")) return "+" + digits(trimmed)
        val d = digits(trimmed)
        return when {
            d.isEmpty() -> trimmed
            d.startsWith("0") -> d                // already local (054…, 00…)
            d.length >= 11 -> "+$d"               // international without "+"
            else -> d
        }
    }

    /** For display: Israeli numbers as "054-353-2522", others unchanged. */
    fun display(number: String): String {
        var d = digits(number)
        if (d.startsWith("972") && d.length >= 11) d = "0" + d.substring(3)
        return when {
            d.startsWith("05") && d.length == 10 -> "${d.take(3)}-${d.substring(3, 6)}-${d.substring(6)}"
            d.startsWith("0") && d.length == 9 -> "${d.take(2)}-${d.substring(2, 5)}-${d.substring(5)}"
            else -> number
        }
    }

    /** True for hidden / private callers (nothing to call back). */
    fun isHidden(number: String): Boolean {
        val d = digits(number)
        return d.length < 5 || d.all { it == '0' }
    }
}
