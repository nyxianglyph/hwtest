package dev.nyxian.hwtest

/**
 * Removes personal identifiers from free text (command output, exception messages)
 * before it reaches a report. Structured values are never read in the first place
 * (no IMEI, phone numbers, ICCID, serials, MACs, SSIDs, accounts, coordinates).
 */
object Redact {
    private val exact = java.util.concurrent.CopyOnWriteArraySet<String>()

    /** Adds an exact secret (e.g. the device serial read via root) to always strip. */
    fun addSecret(s: String?) {
        val v = s?.trim().orEmpty()
        if (v.length >= 6 && v != "unknown") exact += v
    }

    private val mac = Regex("""(?<![0-9A-Fa-f:])([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f:])""")
    private val ip6 = Regex("""(?<![\w:])[0-9A-Fa-f]{0,4}(?::[0-9A-Fa-f]{0,4}){3,8}(?![\w:])""")
    private val ip4 = Regex("""(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])""")
    private val longNum = Regex("""(?<!\d)\d{14,22}(?!\d)""")
    private val phone = Regex("""\+\d{7,15}""")
    private val email = Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""")
    private val ssid = Regex("""(?i)\b(b?ssid|networkname|wifi_name)(["']?\s*[=:]\s*)("[^"]*"|\S+)""")
    private val ids = Regex("""(?i)\b(serialno|serial_number|serialnumber|serial|imei\d?|iccid|imsi|msisdn|meid|esn|android_id|device_unique_id|deviceuniqueid)(["']?\s*[=:]\s*)("[^"]*"|\S+)""")
    private val gps = Regex("""(?i)\b(lat|lon|lng|latitude|longitude)(\s*[=:]\s*)-?\d+\.\d+""")
    private val btName = Regex("""(?i)\b(name|alias|device_name|bluetooth_name)(\s*[=:]\s*)("[^"]*")""")

    fun text(s: String?): String {
        if (s.isNullOrEmpty()) return s ?: ""
        var t: String = s
        for (e in exact) t = t.replace(e, "<serial>")
        t = ids.replace(t) { it.groupValues[1] + it.groupValues[2] + "<redacted>" }
        t = ssid.replace(t) { it.groupValues[1] + it.groupValues[2] + "<redacted>" }
        t = gps.replace(t) { it.groupValues[1] + it.groupValues[2] + "<loc>" }
        t = btName.replace(t) { it.groupValues[1] + it.groupValues[2] + "<name>" }
        t = mac.replace(t, "<mac>")
        t = ip6.replace(t) { m -> if (m.value.count { it == ':' } >= 3 && m.value.any { it.isLetterOrDigit() }) "<ip6>" else m.value }
        t = ip4.replace(t, "<ip4>")
        t = email.replace(t, "<email>")
        t = phone.replace(t, "<phone>")
        t = longNum.replace(t, "<num>")
        return t
    }

    fun lines(s: String?): List<String> = text(s).lines()
}
