package com.talashko.tasks.feature.case

import com.talashko.tasks.feature.case.adapter.telegram.CaseCallbacks
import com.talashko.tasks.feature.case.adapter.telegram.CaseCommands
import com.talashko.tasks.feature.case.adapter.telegram.CaseDocs
import com.talashko.tasks.feature.case.adapter.telegram.CaseEdit
import com.talashko.tasks.feature.case.adapter.telegram.CheckpointFlow
import com.talashko.tasks.feature.case.adapter.telegram.IntakeFlow
import com.talashko.tasks.feature.case.usecase.ExportCases
import com.talashko.tasks.feature.case.usecase.ExportClients
import com.talashko.tasks.feature.case.usecase.MorningDigest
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
 * [exporter]/[clientExporter] are null when the Google Sheets backup is not
 * configured: /export then says so and no periodic export job is scheduled, so
 * the bot runs exactly as before. They are configured together (one sheet, two
 * tabs), so either both are set or both are null.
 */
class CaseModule(
    intake: IntakeFlow,
    checkpoint: CheckpointFlow,
    callbacks: CaseCallbacks,
    commands: CaseCommands,
    edit: CaseEdit,
    docs: CaseDocs,
    private val digest: MorningDigest,
    private val timedDispatch: TimedReminderDispatch,
    private val exporter: ExportCases?,
    private val clientExporter: ExportClients?,
) : FeatureModule {

    override val flows: List<ConversationFlow> = listOf(intake.flow(), checkpoint.flow(), edit.flow(), docs.flow())

    override val callbacks: List<CallbackHandler> = callbacks.handlers() + edit.callbacks() + docs.callbacks()

    override val commands: List<Command> = commands.commands() + edit.command() + docs.command() + exportCommand()

    override val jobs: List<ScheduledJob> = buildList {
        // The untimed (09:00) reminders arrive batched in one morning message;
        // fires once, on the first tick at or after 09:00 local.
        add(ScheduledJob("morning-digest", interval = 15.minutes) { digest() })
        // The reminders that carry an explicit time are delivered individually;
        // a 1-minute tick keeps "напомни в 18:00" close to 18:00.
        add(ScheduledJob("timed-dispatch", interval = 1.minutes) { timedDispatch() })
        // Periodic backup snapshot to Google Sheets, only when configured: both
        // tabs (cases, then clients) in one job. clientExporter is set whenever
        // exporter is, but a safe call keeps the job honest if that ever changes.
        exporter?.let { export ->
            add(ScheduledJob("sheets-export", interval = 30.minutes) {
                export.invoke()
                clientExporter?.invoke()
            })
        }
    }

    private fun exportCommand(): Command {
        val caseExport = exporter // local vals so they smart-cast inside the handler lambda
        val clientExport = clientExporter
        return Command("export", "выгрузить кейсы и клиентов в Google Sheets") {
            if (caseExport == null) {
                OutgoingMessage("Выгрузка в Google Sheets не настроена (нужны GOOGLE_SHEET_ID и ключ сервис-аккаунта).")
            } else {
                runCatching {
                    val cases = caseExport.invoke()
                    val clients = clientExport?.invoke() ?: 0
                    OutgoingMessage("Выгрузил в таблицу: кейсов $cases, клиентов $clients.")
                }.getOrElse {
                    log.error(it) { "manual /export failed" }
                    OutgoingMessage("Не удалось выгрузить в таблицу. Проверь доступ сервис-аккаунта; ошибка в логе.")
                }
            }
        }
    }
}
