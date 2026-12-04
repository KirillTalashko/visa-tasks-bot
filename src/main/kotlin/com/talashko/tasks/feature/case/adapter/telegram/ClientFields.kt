package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.Client

/**
 * The client fields the operator can edit after creation, in menu order. [key] is
 * the column name (also the whitelist the repository checks); [label] is shown;
 * [value] reads the current value for the edit menu. Shared by the edit menu
 * rendering ([ClientView.editMenu]) and the edit flow ([ClientEdit]).
 */
internal data class ClientField(val key: String, val label: String, val value: (Client) -> String)

internal val CLIENT_FIELDS: List<ClientField> = listOf(
    ClientField("full_name", "Имя и фамилия") { it.fullName },
    ClientField("telegram", "Telegram") { it.telegram },
    ClientField("phone", "Телефон") { it.phone },
    ClientField("email", "Email") { it.email },
    ClientField("citizenship", "Гражданство") { it.citizenship },
    ClientField("residence", "Проживание") { it.residence },
    ClientField("birth_date", "Дата рождения") { it.birthDate },
    ClientField("first_contact_date", "Первое обращение") { it.firstContactDate },
    ClientField("last_contact_date", "Последнее обращение") { it.lastContactDate },
    ClientField("source", "Источник") { it.source },
    ClientField("referred_by", "Кто рекомендовал") { it.referredBy },
    ClientField("family_id", "Family ID") { it.familyId },
    ClientField("comment", "Комментарий") { it.comment },
)

internal val CLIENT_FIELD_BY_KEY: Map<String, ClientField> = CLIENT_FIELDS.associateBy { it.key }

/**
 * A field value is only shown for reference in the edit menu and the confirmation
 * note, not read in full there, so it is clipped: one pasted multi-line comment
 * could otherwise push the whole reply past Telegram's 4096-character message limit
 * and the send would fail silently. The stored value itself is never truncated.
 */
internal const val FIELD_VALUE_MAX = 200

internal fun clip(value: String): String =
    if (value.length <= FIELD_VALUE_MAX) value else value.take(FIELD_VALUE_MAX) + "…"
