package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Case
import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage

/**
 * Renders a client card: the person's data, then the history of their cases, then
 * the auto-computed aggregates (feature-case.md, the /client screens). Blank
 * fields are hidden so a sparsely-filled client stays readable.
 *
 * A telegram adapter, so it may reach for [RussianDate] to format the fallback
 * "last contact" date.
 */
class ClientView(private val dates: RussianDate) {

    /** The card with its [➕ Новый кейс] button - what /client shows. */
    fun card(client: Client, cases: List<Case>): OutgoingMessage =
        OutgoingMessage(
            cardText(client, cases),
            keyboard = listOf(listOf(Button("➕ Новый кейс", "case:new:${client.id.value}"))),
        )

    /** Just the text of the card - used where a button cannot go (an intake confirmation). */
    fun cardText(client: Client, cases: List<Case>): String = buildString {
        appendLine("📇 ${client.fullName} (${client.code})")

        val tg = buildList {
            if (client.telegram.isNotBlank()) add(client.telegram)
            if (client.telegramId.isNotBlank()) add("id ${client.telegramId}")
        }
        if (tg.isNotEmpty()) appendLine("Telegram: ${tg.joinToString(" · ")}")
        if (client.phone.isNotBlank()) appendLine("Телефон: ${client.phone}")
        if (client.email.isNotBlank()) appendLine("Email: ${client.email}")

        val geo = buildList {
            if (client.citizenship.isNotBlank()) add("гражданство ${client.citizenship}")
            if (client.residence.isNotBlank()) add("проживание ${client.residence}")
        }
        if (geo.isNotEmpty()) appendLine(geo.joinToString(" · ").replaceFirstChar { it.uppercase() })
        if (client.birthDate.isNotBlank()) appendLine("Дата рождения: ${client.birthDate}")
        if (client.firstContactDate.isNotBlank()) appendLine("Первое обращение: ${client.firstContactDate}")

        val source = buildString {
            if (client.source.isNotBlank()) append(client.source)
            if (client.referredBy.isNotBlank()) append(if (isEmpty()) client.referredBy else " (${client.referredBy})")
        }
        if (source.isNotBlank()) appendLine("Источник: $source")
        if (client.familyId.isNotBlank()) appendLine("Family ID: ${client.familyId}")
        if (client.comment.isNotBlank()) appendLine("Комментарий: ${client.comment}")

        appendLine()
        if (cases.isEmpty()) {
            append("Кейсов пока нет.")
        } else {
            appendLine("История кейсов (${cases.size}):")
            cases.forEach { appendLine(historyLine(it)) }

            appendLine()
            append("Всего кейсов: ${cases.size} · выручка: ${money(cases.sumOf { it.cost })}")

            val latest = cases.maxByOrNull { it.createdAt }
            val lastContact = client.lastContactDate.ifBlank {
                latest?.let { dates.format(it.createdAt) }.orEmpty()
            }
            val tail = buildList {
                if (lastContact.isNotBlank()) add("последнее обращение: $lastContact")
                if (latest != null && latest.country.isNotBlank()) add("последняя страна: ${latest.country}")
            }
            if (tail.isNotEmpty()) {
                appendLine()
                append(tail.joinToString(" · ").replaceFirstChar { it.uppercase() })
            }
        }
    }.trimEnd()

    private fun historyLine(c: Case): String {
        val parts = buildList {
            add(c.code.ifBlank { "#${c.id.value}" })
            if (c.country.isNotBlank()) add(c.country)
            if (c.visaType.isNotBlank()) add(c.visaType)
            add(status(c))
            if (c.cost > 0) add(money(c.cost))
        }
        return "• ${parts.joinToString(" · ")}"
    }

    private fun status(c: Case): String = when (c.status) {
        Case.Status.ACTIVE -> c.stage.ifBlank { "в работе" }
        Case.Status.CLOSED -> when (c.outcome) {
            Case.Outcome.APPROVED -> "закрыт: одобрено"
            Case.Outcome.REFUSED -> "закрыт: отказ"
            null -> "закрыт"
        }
    }

    private companion object {
        /** "40000" -> "40 000 ₽": manual thousands grouping, so it does not depend on the JVM locale. */
        fun money(n: Int): String {
            val grouped = n.toString().reversed().chunked(3).joinToString(" ").reversed()
            return "$grouped ₽"
        }
    }
}
