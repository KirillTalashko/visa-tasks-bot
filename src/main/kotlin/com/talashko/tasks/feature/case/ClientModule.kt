package com.talashko.tasks.feature.case

import com.talashko.tasks.feature.case.adapter.telegram.CaseUnderClientFlow
import com.talashko.tasks.feature.case.adapter.telegram.ClientView
import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.platform.CallbackContext
import com.talashko.tasks.platform.CallbackHandler
import com.talashko.tasks.platform.Command
import com.talashko.tasks.platform.CommandContext
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.StartResult
import com.talashko.tasks.platform.conversation.Step
import com.talashko.tasks.platform.conversation.Validation
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage

/**
 * The client (person) feature's entry points: `/client` to find and open a card,
 * and a questionnaire to create one. Registered as its own [FeatureModule] so it
 * plugs into the router without touching the case module.
 *
 * `/client <фамилия|код>` opens a card (0 miss / 1 card / N pick-list); `/client`
 * with no argument offers a button to start the intake. Case creation lives on
 * the card (a later step); here a client is created and then read.
 */
class ClientModule(
    private val clients: ClientRepository,
    private val cases: CaseRepository,
    private val view: ClientView,
    private val caseUnderClient: CaseUnderClientFlow,
) : FeatureModule {

    override val commands: List<Command> = listOf(
        Command("client", "клиент: /client <фамилия> — карточка, без аргумента — завести") { client(it) },
    )

    override val flows: List<ConversationFlow> = listOf(intakeFlow(), caseUnderClient.flow())

    override val callbacks: List<CallbackHandler> = listOf(
        CallbackHandler("client:open") { open(it) },
    )

    // --- /client ----------------------------------------------------------

    private suspend fun client(ctx: CommandContext): OutgoingMessage {
        val query = ctx.args.joinToString(" ").trim()
        if (query.isEmpty()) {
            return OutgoingMessage(
                "Найти клиента: /client <фамилия / № клиента (CL-000N)>. Или заведи нового:",
                keyboard = listOf(listOf(Button("➕ Завести клиента", "client:new"))),
            )
        }

        // An exact code match (CL-0007) wins; otherwise a name substring search.
        clients.findByCode(query)?.let { return cardOf(it) }
        val found = clients.search(query)
        return when {
            found.isEmpty() -> OutgoingMessage("Никого не нашёл по «$query». /client (без аргумента) — завести нового.")
            found.size == 1 -> cardOf(found.single())
            else -> {
                val shown = found.take(MAX_MATCHES)
                val text = buildString {
                    append("Нашёл несколько по «$query»:")
                    shown.forEach { append("\n• ${it.fullName} (${it.code})") }
                    if (found.size > shown.size) append("\nПоказаны первые ${shown.size} из ${found.size} — уточни.")
                }
                OutgoingMessage(text, shown.map { listOf(Button("📇 ${shortName(it.fullName)}", "client:open:${it.id.value}")) })
            }
        }
    }

    private suspend fun open(ctx: CallbackContext): OutgoingMessage {
        val client = ctx.params.getOrNull(0)?.toLongOrNull()?.let(::ClientId)?.let { clients.findById(it) }
            ?: return OutgoingMessage("Клиент не найден.")
        return cardOf(client)
    }

    private suspend fun cardOf(client: Client): OutgoingMessage =
        view.card(client, cases.casesOfClient(client.id))

    // --- intake (ByCallback "client:new") ---------------------------------

    private fun intakeFlow(): ConversationFlow = ConversationFlow(
        id = "client-intake",
        trigger = ConversationFlow.Trigger.ByCallback("client:new"),
        onStart = { StartResult.Proceed(subjectId = SUBJECT) },
        steps = listOf(
            required("full_name", "Имя и фамилия клиента?"),
            free("telegram", "Telegram (@ник)? («-» пропустить)"),
            free("phone", "Телефон? («-»)"),
            free("email", "Email? («-»)"),
            free("citizenship", "Гражданство? («-»)"),
            free("residence", "Страна проживания? («-»)"),
            free("birth_date", "Дата рождения? («-»)"),
            free("first_contact_date", "Дата первого обращения? («-»)"),
            free("last_contact_date", "Дата последнего обращения? («-» — подтянется при закрытии кейса)"),
            free("source", "Источник? (реклама / рекомендация / …) («-»)"),
            free("referred_by", "Кто рекомендовал? («-»)"),
            familyStep(),
            free("comment", "Комментарий? («-»)"),
            confirm("confirm"),
        ),
        onComplete = { key, answers -> OutgoingMessage(createClient(key, answers)) },
    )

    private suspend fun createClient(key: ConversationKey, a: Answers): String {
        // Resolve the family choice here (a DB call): "новая" gets the next FAM code,
        // a typed code is normalized to FAM-NNNN, blank stays blank.
        val familyId = resolveFamily(a["family_id"].orEmpty())
        val client = clients.create(
            ClientDraft(
                fullName = a.getValue("full_name"),
                telegram = a["telegram"].orEmpty(),
                phone = a["phone"].orEmpty(),
                email = a["email"].orEmpty(),
                citizenship = a["citizenship"].orEmpty(),
                residence = a["residence"].orEmpty(),
                birthDate = a["birth_date"].orEmpty(),
                firstContactDate = a["first_contact_date"].orEmpty(),
                lastContactDate = a["last_contact_date"].orEmpty(),
                source = a["source"].orEmpty(),
                referredBy = a["referred_by"].orEmpty(),
                familyId = familyId,
                comment = a["comment"].orEmpty(),
            ),
        )
        // A brand-new client has no cases yet.
        return "✅ Клиент заведён: ${client.fullName} (${client.code}).\n\n${view.cardText(client, emptyList())}"
    }

    /** "новая" -> the next FAM code; a typed code -> normalized; blank -> blank. */
    private suspend fun resolveFamily(raw: String): String {
        val value = raw.trim()
        return when {
            value.isEmpty() -> ""
            familyIsNew(value) -> clients.nextFamilyCode()
            else -> normalizeFamilyCode(value)
        }
    }

    // --- step builders ----------------------------------------------------

    private fun required(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { input ->
            val value = input.trim()
            if (value.isEmpty()) Validation.Reject("Нужен непустой ответ. $question") else Validation.Accept(value)
        },
    )

    private fun free(key: String, question: String) = Step(
        key = key,
        prompt = { question },
        validate = { Validation.Accept(cleanDash(it)) },
    )

    /**
     * The family question, phrased from a live lookup: it searches namesakes by
     * the entered surname and, if any already belong to a family, offers to attach
     * to it (feature-case.md, the /client intake). The value is kept raw here and
     * turned into a FAM-code in [resolveFamily] at save time.
     */
    private fun familyStep() = Step(
        key = "family_id",
        prompt = { a ->
            val families = familiesOfNamesakes(a["full_name"].orEmpty())
            if (families.isNotEmpty()) {
                val lines = families.joinToString("\n") { (code, who) -> "• $code — $who" }
                "Семья? Нашёл однофамильцев:\n$lines\n" +
                    "Впиши код (напр. ${families.first().first}) — привязать, «новая» — новая семья, «-» — пропустить."
            } else {
                "Семья? «новая» — заведу новый код, «-» — пропустить."
            }
        },
        validate = { Validation.Accept(cleanDash(it)) },
    )

    /**
     * Namesakes who already belong to a family, grouped as (FAM code -> member
     * names). The names matter: the search is a substring match, so it can turn up
     * a coincidental hit ("Ким" inside "Акимов"), and showing who is in the family
     * lets the operator tell a real relative from a spurious one.
     */
    private suspend fun familiesOfNamesakes(fullName: String): List<Pair<String, String>> {
        val surname = surnameOf(fullName)
        if (surname.isEmpty()) return emptyList()
        return clients.search(surname)
            .filter { it.familyId.isNotBlank() }
            .groupBy { it.familyId }
            .toSortedMap()
            .map { (code, members) -> code to members.joinToString(", ") { it.fullName } }
    }

    private fun confirm(key: String) = Step(
        key = key,
        prompt = { summary(it) },
        validate = { input ->
            when (asBool(input)) {
                true -> Validation.Accept("yes")
                false -> Validation.Cancel("Отменено, клиент не создан. /client — начать заново.")
                null -> Validation.Reject("Сохранить клиента? Ответьте да или нет.")
            }
        },
    )

    private fun summary(a: Answers): String = buildString {
        appendLine("Проверьте клиента:")
        appendLine("ФИО: ${a["full_name"]}")
        line("Telegram", a["telegram"])
        line("Телефон", a["phone"])
        line("Email", a["email"])
        line("Гражданство", a["citizenship"])
        line("Проживание", a["residence"])
        line("Дата рождения", a["birth_date"])
        line("Первое обращение", a["first_contact_date"])
        line("Последнее обращение", a["last_contact_date"])
        line("Источник", a["source"])
        line("Рекомендовал", a["referred_by"])
        line("Family ID", familyShown(a["family_id"].orEmpty()))
        line("Комментарий", a["comment"])
        append("\nСохранить? (да / нет)")
    }

    private fun StringBuilder.line(label: String, value: String?) {
        if (!value.isNullOrBlank()) appendLine("$label: $value")
    }

    private companion object {
        const val SUBJECT = "client:new"
        const val MAX_MATCHES = 10

        val YES = setOf("да", "д", "ага", "yes", "y", "+")
        val NO = setOf("нет", "н", "no", "n", "-")

        fun asBool(input: String): Boolean? = when (input.trim().lowercase()) {
            in YES -> true
            in NO -> false
            else -> null
        }

        /** A lone "-" is the user's "skip"; store it as empty. */
        fun cleanDash(raw: String?): String = raw.orEmpty().trim().let { if (it == "-") "" else it }

        fun shortName(fullName: String): String = fullName.trim().substringBefore(' ').ifEmpty { fullName }

        val NEW_FAMILY = setOf("новая", "new", "+")
        val DIGITS = Regex("""\d+""")

        /** Surname = the last whitespace-separated token of "Имя Фамилия". */
        fun surnameOf(fullName: String): String =
            fullName.trim().split(Regex("""\s+""")).lastOrNull().orEmpty()

        fun familyIsNew(raw: String): Boolean = raw.trim().lowercase() in NEW_FAMILY

        /** "FAM-3" / "3" / "fam-0003" -> "FAM-0003"; a non-numeric label is kept trimmed. */
        fun normalizeFamilyCode(raw: String): String {
            val n = DIGITS.find(raw)?.value?.toIntOrNull() ?: return raw.trim()
            return "FAM-%04d".format(n)
        }

        /** How the family choice reads in the confirmation summary. */
        fun familyShown(raw: String): String = when {
            raw.trim().isEmpty() -> ""
            familyIsNew(raw) -> "новая семья (код присвоится)"
            else -> normalizeFamilyCode(raw)
        }
    }
}
