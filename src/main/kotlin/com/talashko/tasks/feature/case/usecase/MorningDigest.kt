package com.talashko.tasks.feature.case.usecase

import com.talashko.tasks.feature.case.model.ActionWithClient
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.DigestLog
import com.talashko.tasks.feature.case.port.Notifier
import com.talashko.tasks.shared.Button
import com.talashko.tasks.shared.OutgoingMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val log = KotlinLogging.logger {}

/**
 * One morning message instead of a flood of individual reminders (feature-case.md
 * section 7). Runs every 15 minutes; the first tick at or after 09:00 in the
 * display zone that has not yet sent today's digest sends it.
 *
 * This REPLACES per-reminder dispatch: every reminder is anchored at 09:00 local
 * (see RussianDate), so the daily 09:00 digest is their natural, complete
 * delivery - and the whole point is not to get five separate pings at nine.
 *
 * The "⚠️ без движения" block is the most valuable part: on 30 cases you will not
 * notice one silently stuck, and in visa work that is the failure that costs a
 * client. A reminder that was sent but never acted on resurfaces here after a few
 * days.
 *
 * Idempotency: the digest_log row for today is the single guard. It is written
 * only after a successful send, and marking reminders as notified is tied to
 * being the first to write it - so a restart at 09:05 does not resend once that
 * row is committed. A crash in the narrow window between the send and the commit
 * resends on restart: the accepted at-least-once trade, since a duplicate digest
 * is a far smaller sin than a lost one.
 */
class MorningDigest(
    private val cases: CaseRepository,
    private val digestLog: DigestLog,
    private val notifier: Notifier,
    private val clock: Clock,
    private val zone: TimeZone,
    private val digestHour: Int = 9,
    private val stalledThreshold: Duration = 3.days,
) {
    /** Returns true if a digest was sent on this call. */
    suspend operator fun invoke(): Boolean {
        val now = clock.now()
        val local = now.toLocalDateTime(zone)
        if (local.hour < digestHour) return false // still night

        val today = local.date
        if (digestLog.wasSentOn(today)) return false // already greeted today

        // Only untimed (09:00) reminders belong in the digest; timed ones are
        // delivered individually at their own time by the timed-dispatch job.
        val due = cases.findDue(now).filter { !it.action.timed }
        val stalled = cases.findStalled(now, stalledThreshold)
        val message = build(due, stalled, now)

        if (!notifier.notifyOwner(message)) return false // undelivered -> retry next tick

        // recordSent is atomic (INSERT ... ON CONFLICT DO NOTHING); marking the
        // reminders is tied to being the first writer, so a racing restart in the
        // gap does not double-mark.
        if (digestLog.recordSent(today, now, due.size)) {
            for (item in due) cases.markNotified(item.action.id, item.action.remindAt, now)
            log.info { "sent morning digest: ${due.size} reminder(s), ${stalled.size} stalled" }
        }
        return true
    }

    private suspend fun build(
        due: List<ActionWithClient>,
        stalled: List<ActionWithClient>,
        now: Instant,
    ): OutgoingMessage {
        if (due.isEmpty() && stalled.isEmpty()) {
            // Still send one line - a daily "жив, активных N" heartbeat is the
            // cheapest monitoring there is (deploy-vps.md section 11).
            return OutgoingMessage("Доброе утро! Сегодня напоминаний нет.\nАктивных кейсов: ${cases.listActive().size}.")
        }

        val text = buildString {
            append("Доброе утро!")
            if (due.isNotEmpty()) {
                append("\n\nСегодня напоминаний: ${due.size}")
                due.forEach { item ->
                    append("\n• ${item.clientName} (${item.country}) — ${item.action.text}")
                }
            }
            if (stalled.isNotEmpty()) {
                append("\n\n⚠️ Без движения:")
                stalled.forEach { item ->
                    val days = ((now - (item.action.notifiedAt ?: now)).inWholeDays)
                    append("\n• ${item.clientName} (${item.country}) — ${item.action.text} ($days дн.)")
                }
            }
        }

        // Buttons are labelled by the client's name so a row maps to its text
        // line at a glance - "✅ Кирилл" for "Кирилл (Испания) — заполнить ЛК".
        val keyboard = buildList {
            due.forEach { item ->
                val id = item.action.id.value
                val who = shortName(item.clientName)
                add(listOf(Button("✅ $who", "act:done:$id"), Button("⏰ $who", "act:snooze:$id")))
            }
            stalled.forEach { item ->
                add(listOf(Button("📁 ${shortName(item.clientName)}", "case:open:${item.caseId.value}")))
            }
        }

        return OutgoingMessage(text, keyboard)
    }

    private companion object {
        /** First word of the name, so a button label stays short. */
        fun shortName(clientName: String): String = clientName.trim().substringBefore(' ').ifEmpty { clientName }
    }
}
