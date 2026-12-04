package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.ActionDraft
import com.talashko.tasks.feature.case.model.CaseDraft
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.model.DocumentDraft
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.OutgoingMessage

/**
 * The "new case under this client" questionnaire, started from the [➕ Новый кейс]
 * button on a client card (feature-case.md, the /client screens). It is the case
 * intake, client-aware: the client is already known, so it never asks for a name;
 * instead it opens with the country code that forms the case's human-readable id
 * ("UK-0264"). It is the only case-creation path - there is no client-less intake.
 *
 * The client the case is for travels in the callback ("case:new:<clientId>") and
 * is resolved once, in [onStart] - a case can only be created under a client that
 * exists, and the client's name is seeded so the summary and the denormalized
 * [CaseDraft.clientName] need no second lookup.
 */
class CaseUnderClientFlow(
    private val clients: ClientRepository,
    private val cases: CaseRepository,
    private val dates: RussianDate,
) {
    fun flow(): ConversationFlow = ConversationFlow(
        id = "case-under-client",
        trigger = ConversationFlow.Trigger.ByCallback("case:new"),
        onStart = ::start,
        steps = listOf(
            countryCode("country", "Код страны для номера кейса? Выбери кнопкой или впиши код (UK, FR, US…)."),
            free("visa_type", "Тип визы? (Visitor, Schengen, B1/B2…) («-» пропустить)"),
            free("trip_dates", "Даты поездки? (как есть, «декабрь 2026») («-»)"),
            money("cost", "Стоимость услуги, ₽? (число, «-» — пропустить)"),
            money("paid_amount", "Сколько уже оплачено, ₽? (число, «-» — 0)"),
            free("submission_date", "Дата подачи? (как есть, можно «не известно») («-»)"),
            free("docs_received", "Какие документы уже получены? (через запятую, «-»)"),
            free("docs_missing", "Каких документов не хватает? (через запятую, «-»)"),
            required("next_action", "Первое действие — что нужно сделать?"),
            reminder("remind_at", "Когда напомнить? («20.09», «20 сентября», «+3»). Со временем: «20.09 15:30»."),
            confirm("confirm"),
        ),
        onComplete = { key, answers -> OutgoingMessage(create(key, answers)) },
    )

    // --- start ------------------------------------------------------------

    /**
     * Resolves the client from the button ("case:new:<clientId>") before the first
     * question. A missing or unknown id aborts the flow instead of creating an
     * orphan case: the button is the only way in, so a bad id means a stale card.
     */
    private suspend fun start(param: String): StartResult {
        val client = param.toLongOrNull()?.let(::ClientId)?.let { clients.findById(it) }
            ?: return StartResult.Abort("Клиент не найден — карточка устарела. /client — открыть заново.")
        return StartResult.Proceed(
            subjectId = "case:new:${client.id.value}",
            seed = mapOf("client_id" to client.id.value.toString(), "client_name" to client.fullName),
        )
    }

    // --- steps ------------------------------------------------------------

    private fun required(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            val value = input.trim()
            if (value.isEmpty()) Validation.Reject("Нужен непустой ответ. $question")
            else Validation.Accept(value)
        },
    )

    private fun free(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { Validation.Accept(cleanDash(it)) },
    )

    /**
     * The 2–5 letter code that prefixes the case id ("UK" -> "UK-0264"). Latin and
     * uppercased on purpose: the id is compared and shown, and a Cyrillic or free-
     * text country here would make an id no one can dictate over the phone.
     */
    private fun countryCode(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        // Buttons for the common countries (value = the code); anything else is typed.
        keyboard = { countryButtonRows() },
        validate = { input ->
            val code = input.trim().uppercase()
            if (CODE.matches(code)) Validation.Accept(code)
            else Validation.Reject("Нужен короткий код латиницей: UK, FR, US, USA. $question")
        },
    )

    /** Whole rubles. A lone "-" or blank means "not set" -> 0; spaces in "40 000" are ignored. */
    private fun money(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            when (val amount = parseMoney(input)) {
                null -> Validation.Reject("Нужна сумма числом, например 40000. «-» — пропустить. $question")
                else -> Validation.Accept(amount.toString())
            }
        },
    )

    private fun reminder(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            when (val parsed = dates.parseReminder(input)) {
                is RussianDate.Parsed.Ok -> Validation.Accept(encodeRemind(parsed.remindAt, parsed.timed))
                is RussianDate.Parsed.Error -> Validation.Reject(parsed.message)
            }
        },
    )

    private fun confirm(key: String) = Step(
        key = key,
        prompt = { summary(it) },
        validate = { input ->
            when (asBool(input)) {
                true -> Validation.Accept("yes")
                false -> Validation.Cancel("Отменено, кейс не создан. Открой карточку клиента и начни заново.")
                null -> Validation.Reject("Сохранить кейс? Ответьте да или нет.")
            }
        },
    )

    // --- rendering & persistence -----------------------------------------

    private fun summary(a: Answers): String {
        val (remindAt, timed) = decodeRemind(a.getValue("remind_at"))
        val cost = a["cost"]?.toIntOrNull() ?: 0
        val paidAmount = a["paid_amount"]?.toIntOrNull() ?: 0
        return buildString {
            appendLine("Проверьте:")
            appendLine("Клиент: ${a["client_name"]}")
            appendLine("Страна (код): ${a["country"]}")
            appendLine("Тип визы: ${orDash(a["visa_type"])}")
            appendLine("Даты поездки: ${orDash(a["trip_dates"])}")
            appendLine("Стоимость: ${costLine(cost)}")
            appendLine("Оплачено: ${money(paidAmount)}${remainderNote(cost, paidAmount)}")
            appendLine("Подача: ${orDash(a["submission_date"])}")
            appendLine("Документы есть: ${docsLine(a["docs_received"])}")
            appendLine("Не хватает: ${docsLine(a["docs_missing"])}")
            appendLine("Действие: ${a["next_action"]}")
            appendLine("Напомнить: ${dates.describe(remindAt, timed)}")
            append("\nСохранить? (да / нет)")
        }
    }

    private suspend fun create(key: ConversationKey, a: Answers): String {
        val clientId = ClientId(a.getValue("client_id").toLong())
        val (answered, timed) = decodeRemind(a.getValue("remind_at"))
        // The remind answer was validated when TYPED, but the confirmation ("да")
        // can land after 09:00 - re-check at save time, or the straddle quietly
        // re-creates the "never fires today" reminder parseReminder now rejects.
        // A missed untimed morning rolls to tomorrow's digest (with a note below);
        // a timed past moment stays - it fires on the next tick, visibly.
        val missedMorning = !timed && dates.missed(answered)
        val remindAt = if (missedMorning) dates.reminderInDays(1) else answered
        val cost = a["cost"]?.toIntOrNull() ?: 0
        val paidAmount = a["paid_amount"]?.toIntOrNull() ?: 0
        // "Paid" means a KNOWN price that is covered. A skipped cost (0) leaves the
        // case untracked, not paid: the operator gets the same close-time "не
        // оплачен" nudge as any other unpaid case, never a false "оплачено".
        val outstanding = cost - paidAmount
        val paid = cost > 0 && paidAmount >= cost

        val documents =
            splitDocs(a["docs_received"]).map { DocumentDraft(it, received = true) } +
                splitDocs(a["docs_missing"]).map { DocumentDraft(it, received = false) }

        val firstAction = ActionDraft(a.getValue("next_action"), remindAt, timed)
        val actions = buildList {
            add(firstAction)
            if (outstanding > 0) add(ActionDraft("уточнить оплату", dates.reminderInDays(2), isPayment = true))
        }

        // code left blank on purpose: the repository derives "<COUNTRY>-NNNN" from
        // the new id, so it is unique by construction (SqliteCaseRepository.create).
        val draft = CaseDraft(
            clientName = a.getValue("client_name"),
            country = a.getValue("country"),
            clientId = clientId,
            visaType = a["visa_type"].orEmpty(),
            cost = cost,
            paidAmount = paidAmount,
            tripDates = a["trip_dates"].orEmpty(),
            paid = paid,
            submissionDate = a["submission_date"].orEmpty(),
            documents = documents,
            initialActions = actions,
        )
        val case = cases.create(draft)

        val rolled = if (missedMorning) " Утро уже прошло — перенёс на завтра." else ""
        val extra = if (outstanding > 0) "\nОстаток ${money(outstanding)} — добавил «уточнить оплату» на послезавтра." else ""
        return "✅ Кейс ${case.code} создан для ${case.clientName}.\n" +
            "Действие «${firstAction.text}», напомню ${dates.describe(remindAt, timed)}.$rolled$extra"
    }

    private companion object {
        val CODE = Regex("[A-Z]{2,5}")

        val YES = setOf("да", "д", "ага", "yes", "y", "+")
        val NO = setOf("нет", "н", "no", "n", "-")

        fun asBool(input: String): Boolean? = when (input.trim().lowercase()) {
            in YES -> true
            in NO -> false
            else -> null
        }

        /** null = reject; a number (0 for a lone "-"/blank) = accept. Spaces in "40 000" are dropped. */
        fun parseMoney(raw: String): Int? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "-") return 0
            val digits = trimmed.replace(" ", "")
            return if (digits.all { it.isDigit() }) digits.toIntOrNull() else null
        }

        /** "40000" -> "40 000 ₽": manual grouping, so it does not depend on the JVM locale. */
        fun money(n: Int): String = "${n.toString().reversed().chunked(3).joinToString(" ").reversed()} ₽"

        /** A skipped price reads "не указана" rather than a misleading "0 ₽". */
        fun costLine(cost: Int): String = if (cost > 0) money(cost) else "не указана"

        /** Empty when there is no price to reconcile against - see [costLine]. */
        fun remainderNote(cost: Int, paidAmount: Int): String {
            if (cost == 0) return ""
            val outstanding = cost - paidAmount
            return if (outstanding > 0) " (остаток ${money(outstanding)})" else " (оплачено полностью)"
        }

        fun splitDocs(raw: String?): List<String> =
            raw.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() && it != "-" }

        fun cleanDash(raw: String?): String = raw.orEmpty().trim().let { if (it == "-") "" else it }

        fun orDash(value: String?): String = value?.takeIf { it.isNotBlank() } ?: "—"

        fun docsLine(raw: String?): String = splitDocs(raw).joinToString(", ").ifEmpty { "—" }
    }
}
