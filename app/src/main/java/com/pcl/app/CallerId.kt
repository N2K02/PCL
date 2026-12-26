package com.pcl.app

import java.text.Normalizer
import java.util.Locale

/**
 * Turning what Android, the Phone app and WhatsApp show for a caller into a clean number and
 * contact name. Pure Kotlin (no Android types) so it can be unit tested.
 *
 * Phone apps and WhatsApp often wrap numbers in invisible direction marks (U+202A…U+202E,
 * U+2066…U+2069, U+200E/U+200F) and use non-breaking spaces. Those must be removed before a
 * label can be recognised as a number or matched against a contact.
 */
object CallerId {
    /** Shown on the Remote, and in Recents, for a call whose number the caller withheld. */
    const val PRIVATE = "Private number"

    /** Labels that mean "no number" because the caller withheld it. */
    private val PRIVATE_LABELS = setOf(
        "private number", "private caller", "private", "no caller id", "restricted", "withheld", "number withheld",
        "hidden number", "anonymous", "blocked", "numéro masqué", "numero privato", "número privado",
        "unterdrückte nummer", "privat"
    )

    /** Labels that say nothing about who is calling. */
    private val PLACEHOLDER_LABELS = setOf(
        "unknown", "unknown number", "unknown caller", "-", "—", "–", "n/a", "na", "null",
        "unavailable", "not available", "no number", "no phone number", "number unknown",
        "incoming call", "ongoing call",
        "outgoing call", "call in progress", "calling", "calling…", "calling...", "phone",
        "voice call", "incoming voice call", "ongoing voice call", "whatsapp voice call",
        "video call", "incoming video call", "whatsapp", "whatsapp business",
        "telegram", "signal", "messenger", "viber", "ongoing video call",
        "dialing", "dialling", "call", "phone call", "sim", "sim call", "private caller id unavailable"
    )

    private val NUMBER = Regex("^\\+?[0-9][0-9() .\\-/]{3,28}[0-9]$")

    /** Removes invisible format characters, turns any space into a plain one and trims. */
    fun clean(label: String?): String {
        if (label == null) return ""
        val sb = StringBuilder(label.length)
        for (ch in label) {
            when {
                Character.getType(ch) == Character.FORMAT.toInt() -> Unit
                ch == '﻿' -> Unit
                Character.isSpaceChar(ch) || ch == '\t' || ch == '\n' || ch == '\r' -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim().replace(Regex(" {2,}"), " ")
    }

    /** The label as a phone number (cleaned, original formatting kept), or "" when it isn't one. */
    fun asNumber(label: String?): String {
        val cleaned = clean(label)
        val c = if (cleaned.startsWith("tel:", ignoreCase = true)) cleaned.substring(4).trim() else cleaned
        return if (NUMBER.matches(c) && c.count(Char::isDigit) >= 5) c else ""
    }

    /**
     * A value from a real phone-number field (keypad, contact, call log or SIM state) that can be
     * dialled, or "". Unlike [asNumber], which guesses from a label, it accepts the 3 and 4 digit
     * service numbers that operators use. Codes with * or # are refused: they change SIM settings.
     */
    fun asDialable(value: String?): String {
        val long = asNumber(value)
        if (long.isNotEmpty()) return long
        val c = clean(value).removePrefix("tel:").trim()
        return if (SHORT_NUMBER.matches(c)) c.replace(" ", "").replace("-", "") else ""
    }

    private val SHORT_NUMBER = Regex("^[0-9](?:[ -]?[0-9]){2,3}$")

    /** Two number fields for the same line; short service numbers must be identical. */
    fun sameLine(first: String, second: String): Boolean {
        val a = asDialable(first)
        val b = asDialable(second)
        if (a.isEmpty() || b.isEmpty()) return false
        return if (a.length <= 4 || b.length <= 4) a == b else sameNumber(a, b)
    }

    fun isPrivate(label: String?): Boolean = clean(label).lowercase(Locale.ROOT) in PRIVATE_LABELS

    /** True when the label is a generic placeholder or a withheld-number label, not a name. */
    private val GENERIC_CALL = Regex(
        "^(?:(?:incoming|outgoing|ongoing|missed|active|connecting) )?" +
            "(?:(?:whatsapp(?: business)?|telegram|signal|messenger|viber) )?" +
            "(?:(?:voice|video) )?call(?: in progress)?$"
    )

    fun isPlaceholder(label: String?): Boolean {
        val c = clean(label).lowercase(Locale.ROOT)
        return c.isEmpty() || c in PLACEHOLDER_LABELS || c in PRIVATE_LABELS ||
            GENERIC_CALL.matches(c)
    }

    /** The label as a contact name, or "" when it is empty, a placeholder or a number. */
    fun asName(label: String?): String {
        val c = clean(label)
        return if (isPlaceholder(c) || asNumber(c).isNotEmpty()) "" else c
    }


    /** The only values allowed as primary caller information on every PCL screen. */
    fun display(name: String?, number: String?, fallback: String): String {
        val realName = asName(name)
        val realNumber = asDialable(number).ifEmpty { asNumber(name) }
        return when {
            realName.isNotEmpty() -> realName
            realNumber.isNotEmpty() -> realNumber
            isPrivate(name) || isPrivate(number) -> PRIVATE
            else -> fallback.ifBlank { "Call" }
        }
    }

    /** Live SIM calls historically showed name and number together. Keep that
     *  detail when both are genuine, without exposing placeholder values. */
    fun displayWithNumber(name: String?, number: String?, fallback: String): String {
        val realName = asName(name)
        val realNumber = asDialable(number).ifEmpty { asNumber(name) }
        return when {
            realName.isNotEmpty() && realNumber.isNotEmpty() -> "$realName ($realNumber)"
            else -> display(name, number, fallback)
        }
    }

    /** A useful non-identifying label when Android did not expose the caller. */
    fun callSummary(kind: String, source: String = "SIM"): String {
        val action = when (kind.trim().uppercase(Locale.ROOT)) {
            "INCOMING", "RINGING" -> "Incoming"
            "OUTGOING" -> "Outgoing"
            "MISSED" -> "Missed"
            "DECLINED" -> "Declined"
            else -> ""
        }
        val app = asName(source).ifBlank {
            val normalized = clean(source).lowercase(Locale.ROOT)
            when {
                normalized == "whatsapp" || normalized == "whatsapp business" -> "WhatsApp"
                normalized == "sim" || normalized == "phone" || normalized == "sim call" -> "SIM"
                normalized in setOf("signal", "telegram", "viber", "messenger") ->
                    source.trim()
                else -> ""
            }
        }
        return listOfNotNull(
            action.takeIf { it.isNotEmpty() },
            app.takeIf { it.isNotEmpty() },
            "call",
        ).joinToString(" ").replaceFirstChar { it.uppercaseChar() }
    }

    /** For comparing names: compatibility-normalised, single-spaced and case-folded. */
    fun nameKey(name: String?): String =
        Normalizer.normalize(clean(name), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    /** True when two numbers are the same line whatever their format or country prefix. */
    fun sameNumber(first: String, second: String): Boolean {
        fun digits(value: String) =
            clean(value).replace("(0)", "").filter(Char::isDigit)
        val a = digits(first)
        val b = digits(second)
        if (a.length < 5 || b.length < 5) return false
        if (a == b) return true
        val (shorter, longer) = if (a.length < b.length) a to b else b to a
        // Do not treat equal-length numbers with differing country prefixes
        // as the same person. Only match full national/international suffixes.
        if (shorter.length == longer.length ||
            longer.length - shorter.length !in 1..4) return false
        val national = shorter.removePrefix("0")
        return national.length >= 7 && longer.endsWith(national)
    }

    /**
     * The number of the contact called [name], or "" when no contact or several different
     * numbers have that name (never guess between two people or two lines).
     */
    fun numberForName(name: String, contacts: List<Contact>): String {
        val key = nameKey(name)
        if (key.length < 2 || isPlaceholder(name)) return ""
        val matches = contacts.filter { nameKey(it.name) == key && it.number.any(Char::isDigit) }
        if (matches.isEmpty()) return ""
        val distinct = ArrayList<Contact>()
        for (m in matches) if (distinct.none { sameNumber(it.number, m.number) }) distinct.add(m)
        return if (distinct.size == 1) distinct[0].number else ""
    }

    /**
     * Resolves a caller label (title or Person name from a notification) into number and name.
     * A label that is itself a number fills the number; a name is looked up in [contacts].
     */
    fun resolve(label: String, contacts: List<Contact>): Pair<String, String> {
        val number = asNumber(label)
        if (number.isNotEmpty()) {
            val name = contacts.firstOrNull { sameNumber(it.number, number) }?.name.orEmpty()
            return number to name
        }
        val name = asName(label)
        return numberForName(name, contacts) to name
    }
}
