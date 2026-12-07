package com.waenhancer.calls

/**
 * Per-contact "always record" / "never record" lists. Pure Kotlin so both the hook in
 * WhatsApp's process and the WAEX settings UI use the same parsing and matching.
 *
 * Entries are phone digits ("421900123456") or LIDs ("123456789@lid"); a preference value is
 * the entries joined by commas.
 */
object CallRecordingRules {
    const val PREF_ALWAYS = "call_recording_always"
    const val PREF_NEVER = "call_recording_never"

    enum class Rule { ALWAYS, NEVER, DEFAULT }

    private val PHONE_SERVERS = setOf("s.whatsapp.net", "c.us", "whatsapp.net")
    private val DIGITS = Regex("\\d{5,20}")
    private val TYPED_NUMBER = Regex("[+]?[\\d\\s\\-().]+")

    /**
     * "421900123456@s.whatsapp.net" or "421900123456" -> "421900123456"; "123@lid" -> "123@lid";
     * groups/blank/other -> null. Device and agent suffixes (":12", ".0") are dropped.
     */
    @JvmStatic
    fun entryFor(jid: String?): String? {
        val value = jid?.trim()?.lowercase() ?: return null
        if (value.isEmpty()) return null
        val at = value.indexOf('@')
        // Suffixes only exist on jids; a bare value must be all digits ("421.900.123" is a typed
        // number for normalizeNumber, not "421" with a device suffix).
        val user = if (at >= 0) stripSuffixes(value.substring(0, at)) else value
        if (!DIGITS.matches(user)) return null
        if (at < 0) return user
        return when (value.substring(at + 1)) {
            in PHONE_SERVERS -> user
            "lid" -> "$user@lid"
            else -> null
        }
    }

    private fun stripSuffixes(user: String): String {
        var end = user.length
        val colon = user.indexOf(':')
        if (colon >= 0) end = minOf(end, colon)
        val dot = user.indexOf('.')
        if (dot >= 0) end = minOf(end, dot)
        return user.substring(0, end)
    }

    /** Digits of a typed number (+, spaces, dashes, leading 00 allowed), 7..15 digits, else null. */
    @JvmStatic
    fun normalizeNumber(input: String?): String? {
        val value = input?.trim() ?: return null
        if (value.isEmpty() || !TYPED_NUMBER.matches(value)) return null
        var digits = value.filter { it in '0'..'9' }
        if (!value.startsWith("+") && digits.startsWith("00")) digits = digits.substring(2)
        return digits.takeIf { it.length in 7..15 }
    }

    @JvmStatic
    fun parse(value: String?): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        if (value.isNullOrBlank()) return result
        for (part in value.split(',')) {
            val clean = part.filterNot { it == '[' || it == ']' || it == '"' || it == '\'' }.trim()
            if (clean.isNotEmpty()) result += clean
        }
        return result
    }

    @JvmStatic
    fun format(entries: Collection<String>): String =
        entries.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")

    @JvmStatic
    fun with(value: String?, entry: String): String {
        val entries = parse(value)
        val clean = entry.trim()
        if (clean.isNotEmpty() && entries.none { same(it, clean) }) entries += clean
        return format(entries)
    }

    @JvmStatic
    fun without(value: String?, entry: String): String {
        val clean = entry.trim()
        return format(parse(value).filterNot { same(it, clean) })
    }

    /**
     * [candidates] are the entries for this call (from [entryFor] of the peer jid and, for a LID,
     * the phone digits). NEVER wins over ALWAYS.
     */
    @JvmStatic
    fun decide(always: String?, never: String?, candidates: Collection<String?>): Rule {
        val keys = candidates.mapNotNullTo(HashSet()) { key(it) }
        if (keys.isEmpty()) return Rule.DEFAULT
        if (parse(never).any { key(it) in keys }) return Rule.NEVER
        if (parse(always).any { key(it) in keys }) return Rule.ALWAYS
        return Rule.DEFAULT
    }

    private fun same(a: String, b: String): Boolean = a == b || (key(a) != null && key(a) == key(b))

    /** Comparable form of a stored entry or candidate. */
    private fun key(value: String?): String? {
        val trimmed = value?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        return entryFor(trimmed) ?: normalizeNumber(trimmed)
    }
}
