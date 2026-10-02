package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.port.ClientRepository

/**
 * Family-code handling shared by the /client intake and the client edit menu, so
 * both read "FAM-3" / "3" / "новая" the same way. Kept in one place on purpose: a
 * divergence here would store the same family under two differently-written codes,
 * splitting it in the namesake search and the Clients sheet.
 */
internal object FamilyCode {
    private val NEW = setOf("новая", "new", "+")
    private val DIGITS = Regex("""\d+""")

    fun isNew(raw: String): Boolean = raw.trim().lowercase() in NEW

    /** "FAM-3" / "3" / "fam-0003" -> "FAM-0003"; a non-numeric label is kept trimmed. */
    fun normalize(raw: String): String {
        val n = DIGITS.find(raw)?.value?.toIntOrNull() ?: return raw.trim()
        return "FAM-%04d".format(n)
    }

    /** "новая" -> the next free FAM code; a typed code -> normalized; blank -> blank. */
    suspend fun resolve(raw: String, clients: ClientRepository): String {
        val value = raw.trim()
        return when {
            value.isEmpty() -> ""
            isNew(value) -> clients.nextFamilyCode()
            else -> normalize(value)
        }
    }

    /** How the family choice reads in the intake confirmation summary (before save). */
    fun shown(raw: String): String = when {
        raw.trim().isEmpty() -> ""
        isNew(raw) -> "новая семья (код присвоится)"
        else -> normalize(raw)
    }
}
