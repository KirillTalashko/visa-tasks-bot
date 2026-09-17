package com.talashko.tasks.feature.case.adapter.telegram

import com.talashko.tasks.feature.case.model.CaseId
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.platform.Command
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.shared.OutgoingMessage
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The read-only navigation commands (feature-case.md §10.6): what is due, what is
 * slipping, and any one case by surname. Each answers with a single message; the
 * schedule lists hang a [✅][⏰] row off every reminder so the operator can close
 * or snooze it without opening the case first.
 *
 * All the day-boundary arithmetic lives in [RussianDate], so "сегодня" and "на
 * неделю" mean the display-zone calendar day here exactly as they do everywhere
 * else - a reminder anchored at 09:00 local lands in the right day, not a day off.
 */
class CaseCommands(
    private val cases: CaseRepository,
    private val dates: RussianDate,
    private val view: CaseView,
    private val clock: Clock,
    private val stalledThreshold: Duration = 3.days,
) {
    fun commands(): List<Command> = listOf(
        Command("today", "напоминания на сегодня (и просрочка)") { today() },
        Command("week", "напоминания на ближайшую неделю") { week() },
        Command("stalled", "кейсы без движения") { stalled() },
        Command("list", "активные кейсы") { list() },
    )

    /**
     * `/case` as a find-flow: `/case Иванов` or `/case UK-0264` resolves at once,
     * a bare `/case` asks for the surname or code and captures the reply.
     */
    fun findFlow(): ConversationFlow = FindFlow(
        command = "case",
        help = "карточка кейса: /case <фамилия | код>",
        prompt = "Кого ищем? Фамилия или код кейса (UK-0264).",
        resolve = ::resolveCase,
    ).flow()

    /**
     * Everything scheduled up to the end of today, overdue included. Overdue is
     * deliberately swept in here (lower bound is the epoch, not this morning): a
     * reminder that slipped yesterday is exactly what a "на сегодня" check must
     * still surface, and /week does not reach back for it.
     */
    private suspend fun today(): OutgoingMessage {
        val due = cases.findScheduledBetween(Instant.DISTANT_PAST, dates.startOfDay(1))
        return view.scheduleList("На сегодня (${due.size}):", due, "На сегодня напоминаний нет.")
    }

    /** Today through the next six days - the week ahead, whole days. */
    private suspend fun week(): OutgoingMessage {
        val week = cases.findScheduledBetween(dates.startOfToday(), dates.startOfDay(7))
        return view.scheduleList("На неделю (${week.size}):", week, "На неделю напоминаний нет.")
    }

    private suspend fun stalled(): OutgoingMessage {
        val now = clock.now()
        val stalled = cases.findStalled(now, stalledThreshold)
        return view.stalledList(
            header = "⚠️ Без движения (${stalled.size}):",
            items = stalled,
            empty = "Всё в движении — застрявших кейсов нет.",
            now = now,
        )
    }

    /** `/case Иванов` / `/case UK-0264` -> the card if one matches, a pick-list if several, a miss otherwise. */
    private suspend fun resolveCase(query: String): OutgoingMessage {
        // An exact code match (UK-0264) wins; otherwise a name substring search.
        cases.findByCode(query)?.let { return caseCard(it.id) }

        val found = cases.search(query)
        return when {
            found.isEmpty() -> OutgoingMessage("Никого не нашёл по «$query». /list — все активные.")
            found.size == 1 -> caseCard(found.single().id)
            else -> {
                // Cap the pick-list: a broad query like "а" must not build a
                // keyboard of a hundred buttons. Ask the user to narrow instead.
                val shown = found.take(MAX_MATCHES)
                val list = view.caseList("Нашёл несколько по «$query»:", shown, "")
                if (found.size > shown.size) {
                    list.copy(text = list.text + "\nПоказаны первые ${shown.size} из ${found.size} — уточни фамилию.")
                } else {
                    list
                }
            }
        }
    }

    /** A tiny window: the case could vanish between search and card. */
    private suspend fun caseCard(id: CaseId): OutgoingMessage {
        val card = cases.card(id) ?: return OutgoingMessage("Кейс не найден.")
        return OutgoingMessage(view.card(card))
    }

    private suspend fun list(): OutgoingMessage {
        val active = cases.listActive()
        return view.caseList("Активные кейсы (${active.size}):", active, "Активных кейсов нет. /client — завести клиента и кейс.")
    }

    private companion object {
        const val MAX_MATCHES = 10
    }
}
