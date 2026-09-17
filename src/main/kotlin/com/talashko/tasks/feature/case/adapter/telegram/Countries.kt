package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.platform.conversation.AnswerButton

/** A country the operator processes: its name (shown) and its short code (stored). */
data class Country(val name: String, val code: String)

/**
 * The countries offered as buttons under the "Код страны?" question. The button's
 * value is the CODE, which becomes the case-id prefix (UK -> UK-0264) and the case's
 * country field. A country not in this list is still handled by typing its code, so
 * the list is a convenience, not a closed set - edit it freely.
 */
val COUNTRIES: List<Country> = listOf(
    Country("Великобритания", "UK"),
    Country("США", "US"),
    Country("Франция", "FR"),
    Country("Германия", "DE"),
    Country("Италия", "IT"),
    Country("Испания", "ES"),
    Country("Нидерланды", "NL"),
    Country("Греция", "GR"),
    Country("Португалия", "PT"),
    Country("Австрия", "AT"),
    Country("Швейцария", "CH"),
    Country("Польша", "PL"),
    Country("Чехия", "CZ"),
    Country("Венгрия", "HU"),
    Country("Бельгия", "BE"),
    Country("Канада", "CA"),
    Country("Австралия", "AU"),
    Country("ОАЭ", "AE"),
    Country("Япония", "JP"),
    Country("Ю. Корея", "KR"),
    Country("Китай", "CN"),
    Country("Турция", "TR"),
    Country("Таиланд", "TH"),
    Country("Сингапур", "SG"),
)

/** The country buttons as rows of three, for the intake's "Код страны?" step. */
fun countryButtonRows(): List<List<AnswerButton>> =
    COUNTRIES.map { AnswerButton("${it.name} ${it.code}", it.code) }.chunked(3)
