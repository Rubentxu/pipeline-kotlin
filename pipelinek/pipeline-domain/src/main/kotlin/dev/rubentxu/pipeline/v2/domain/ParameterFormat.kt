package dev.rubentxu.pipeline.v2.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * A named, bounded text format a declared parameter may require.
 *
 * The set is closed on purpose: every format has a machine-checkable shape stated here, so a
 * client in another runtime can reproduce the same answer from the fixture file the product
 * publishes. Formats of JSON Schema outside this list are not part of the dialect and a
 * declaration that names one is refused.
 */
@Serializable
enum class ParameterFormat(val wireName: String) {
    /** The canonical 8-4-4-4-12 hexadecimal form of a UUID, either case; version and variant bits are not inspected. */
    @SerialName("uuid")
    UUID("uuid"),

    /** A dotted-quad IPv4 address of four decimal octets in 0..255 with no leading zeros. */
    @SerialName("ipv4")
    IPV4("ipv4"),

    /** A real calendar date in the ISO-8601 four-digit-year, two-digit-month, two-digit-day form. */
    @SerialName("date")
    DATE("date"),

    /** An RFC 3339 date-time with an uppercase `T`, an optional fraction and an explicit `Z` or offset. */
    @SerialName("date-time")
    DATE_TIME("date-time"),

    /** A plain ASCII e-mail address: one `@`, a bounded local part and a domain of at least two labels. */
    @SerialName("email")
    EMAIL("email");

    /**
     * Whether [value] satisfies this format in full.
     *
     * The answer is total and effect-free: an empty text never satisfies a format.
     */
    fun accepts(value: String): Boolean = when (this) {
        UUID -> UUID_PATTERN.matches(value)
        IPV4 -> IPV4_PATTERN.matches(value)
        DATE -> DATE_PATTERN.matches(value) && isCalendarDate(value)
        DATE_TIME -> DATE_TIME_PATTERN.matches(value) && isOffsetDateTime(value)
        EMAIL -> isEmail(value)
    }
}

private val UUID_PATTERN = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val IPV4_PATTERN = Regex(
    "(?:(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9][0-9]?|0)\\.){3}" +
        "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9][0-9]?|0)",
)
private val DATE_PATTERN = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val DATE_TIME_PATTERN = Regex(
    "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}" +
        "(?:\\.[0-9]+)?(?:Z|[+-][0-9]{2}:[0-9]{2})",
)
private val EMAIL_LOCAL_PATTERN = Regex("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}")
private val EMAIL_LABEL_PATTERN = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

private fun isCalendarDate(value: String): Boolean =
    try {
        LocalDate.parse(value)
        true
    } catch (_: DateTimeParseException) {
        false
    }

private fun isOffsetDateTime(value: String): Boolean =
    try {
        OffsetDateTime.parse(value)
        true
    } catch (_: DateTimeParseException) {
        false
    }

private fun isEmail(value: String): Boolean {
    if (value.length > 254) return false
    val at = value.indexOf('@')
    if (at <= 0 || at != value.lastIndexOf('@')) return false
    val local = value.substring(0, at)
    val domain = value.substring(at + 1)
    if (!emailLocalFits(local)) return false
    if (domain.isEmpty() || domain.length > 253) return false
    val labels = domain.split('.')
    if (labels.size < 2) return false
    return labels.all { it.isNotEmpty() && it.length <= 63 && EMAIL_LABEL_PATTERN.matches(it) }
}

private fun emailLocalFits(local: String): Boolean {
    if (local.length > 64) return false
    if (!EMAIL_LOCAL_PATTERN.matches(local)) return false
    if (local.startsWith('.') || local.endsWith('.') || local.contains("..")) return false
    return true
}
