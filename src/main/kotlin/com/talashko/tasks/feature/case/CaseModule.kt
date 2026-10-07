package com.talashko.tasks.feature.case

import com.talashko.tasks.feature.case.adapter.telegram.ActionEdit
import com.talashko.tasks.feature.case.adapter.telegram.CaseCallbacks
import com.talashko.tasks.feature.case.adapter.telegram.CaseCommands
import com.talashko.tasks.feature.case.adapter.telegram.CaseDocs
import com.talashko.tasks.feature.case.adapter.telegram.CaseEdit
import com.talashko.tasks.feature.case.adapter.telegram.CheckpointFlow
import com.talashko.tasks.feature.case.adapter.telegram.PaymentActions
import com.talashko.tasks.feature.case.usecase.MorningDigest
import com.talashko.tasks.feature.case.usecase.SheetExport
import com.talashko.tasks.feature.case.usecase.TimedReminderDispatch
import com.talashko.tasks.platform.CallbackHandler
import com.talashko.tasks.platform.Command
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.shared.OutgoingMessage
import com.talashko.tasks.platform.conversation.ConversationFlow
import com.talashko.tasks.platform.scheduler.ScheduledJob
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration.Companion.minutes

private val log = KotlinLogging.logger {}

/**
 * The case feature's entry points, gathered in one place. Adding this feature to
 * the bot is one line in App.kt; the router and scheduler discover everything
 * through here.
 *
 * [sheetExport] is null when the Google Sheets backup is not configured: /export
 * then says so and no periodic export job is scheduled, so the bot runs exactly as
 * before. When set, it writes all three tabs (cases, clients, dashboard).
 */
class CaseModule(
    checkpoint: CheckpointFlow,
    callbacks: CaseCallbacks,
    commands: CaseCommands,
    edit: CaseEdit,
    actionEdit: ActionEdit,
    docs: CaseDocs,
    payments: PaymentActions,
    private val digest: MorningDigest,
    private val timedDispatch: TimedReminderDispatch,
    private val sheetExport: SheetExport?,
) : FeatureModule {

    // /case, /edit and /docs are find-flows: given a surname or code inline they
    // resolve at once, and bare they ask for one - so a typed answer reaches the
    // search instead of leaking into whatever dialog was last open.
    override val flows: List<ConversationFlow> = listOf(
        checkpoint.flow(),
        callbacks.snoozeFlow(),
        commands.findFlow(),
        edit.setFlow(),
        edit.findFlow(),
        actionEdit.textFlow(),
        actionEdit.timeFlow(),
        docs.addFlow(),
        docs.findFlow(),
        payments.gotFlow(),
        payments.snoozeFlow(),
    )

    override val callbacks: List<CallbackHandler> = callbacks.handlers() + edit.callbacks() + docs.callbacks()

    override val commands: List<Command> = commands.commands() + exportCommand()

    override val jobs: List<ScheduledJob> = buildList {
        // The untimed (09:00) reminders arrive batched in one morning message;
        // fires once, on the first tick at or after 09:00 local.
        add(ScheduledJob("morning-digest", interval = 15.minutes) { digest() })
        // The reminders that carry an explicit time are delivered individually;
        // a 1-minute tick keeps "напомни в 18:00" close to 18:00.
        add(ScheduledJob("timed-dispatch", interval = 1.minutes) { timedDispatch() })
        // Periodic backup snapshot to Google Sheets, only when configured: all
        // three tabs (cases, clients, dashboard) in one job.
        sheetExport?.let { export ->
            add(ScheduledJob("sheets-export", interval = 30.minutes) { export.invoke() })
        }
    }

    private fun exportCommand(): Command {
        val export = sheetExport // local val so it smart-casts inside the handler lambda
        return Command("export", "выгрузить кейсы и клиентов в Google Sheets") {
            if (export == null) {
                OutgoingMessage("Выгрузка в Google Sheets не настроена (нужны GOOGLE_SHEET_ID и ключ сервис-аккаунта).")
            } else {
                runCatching { OutgoingMessage("Выгрузил в таблицу: ${export.invoke()}.") }
                    .getOrElse {
                        log.error(it) { "manual /export failed" }
                        OutgoingMessage("Не удалось выгрузить в таблицу. Проверь доступ сервис-аккаунта; ошибка в логе.")
                    }
            }
        }
    }
}
