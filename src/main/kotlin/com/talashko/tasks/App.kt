package com.talashko.tasks

import com.talashko.tasks.feature.case.CaseModule
import com.talashko.tasks.feature.case.ClientModule
import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.persistence.SqliteClientRepository
import com.talashko.tasks.feature.case.adapter.telegram.ClientEdit
import com.talashko.tasks.feature.case.adapter.telegram.ClientView
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.feature.case.adapter.sheets.GoogleSheets
import com.talashko.tasks.feature.case.adapter.telegram.ActionEdit
import com.talashko.tasks.feature.case.adapter.telegram.CaseCallbacks
import com.talashko.tasks.feature.case.adapter.telegram.CaseCommands
import com.talashko.tasks.feature.case.adapter.telegram.CaseDocs
import com.talashko.tasks.feature.case.adapter.telegram.CaseEdit
import com.talashko.tasks.feature.case.adapter.telegram.CaseUnderClientFlow
import com.talashko.tasks.feature.case.adapter.telegram.CaseView
import com.talashko.tasks.feature.case.adapter.telegram.CheckpointFlow
import com.talashko.tasks.feature.case.adapter.telegram.PaymentActions
import com.talashko.tasks.feature.case.adapter.telegram.RussianDate
import com.talashko.tasks.feature.case.adapter.telegram.TelegramNotifier
import com.talashko.tasks.feature.case.adapter.persistence.SqliteDigestLog
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.Notifier
import com.talashko.tasks.feature.case.port.Spreadsheet
import com.talashko.tasks.feature.case.usecase.ExportCases
import com.talashko.tasks.feature.case.usecase.ExportClients
import com.talashko.tasks.feature.case.usecase.ExportDashboard
import com.talashko.tasks.feature.case.usecase.MorningDigest
import com.talashko.tasks.feature.case.usecase.SheetExport
import com.talashko.tasks.feature.case.usecase.TimedReminderDispatch
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.platform.conversation.ConversationCleanup
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.Migrations
import com.talashko.tasks.platform.scheduler.Scheduler
import com.talashko.tasks.platform.telegram.TelegramGateway
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * Composition root: the one place where concrete implementations are chosen and
 * wired. Wiring stays explicit and readable - no DI framework at this size.
 *
 * Cases are created under a client (the card's ➕ button), the checkpoint loop
 * moves them forward on button presses, and the morning digest delivers reminders
 * once a day. New features join here as one more module in the list.
 */
fun main() {
    val config = Config.fromEnv()
    val clock = Clock.System

    // The single most common misconfiguration: a token but no owner. The bot
    // then answers everyone yet delivers no reminders, and the only symptom is a
    // case that silently never fires. Say it loudly, once, at startup.
    if (config.ownerChatId == null) {
        log.warn {
            "OWNER_CHAT_ID is not set — the bot will answer everyone and NO reminders will be delivered. " +
                "Send /start to the bot to get your chat id, set OWNER_CHAT_ID to it, and restart."
        }
    }

    val database = Database.open(config.dbPath)
    runBlocking { Migrations.apply(database) }

    // systemd sends SIGTERM on stop and restart; close the database so the WAL
    // is checkpointed cleanly instead of recovered on next start.
    Runtime.getRuntime().addShutdownHook(Thread { log.info { "Shutting down" }; database.close() })

    // The bot both polls and sends. It is built after the router (which needs
    // the feature, which needs the notifier), so the notifier reaches it through
    // a supplier resolved at send time - a job only fires long after startup.
    // This one lateinit is what breaks the otherwise-circular wiring.
    lateinit var gateway: TelegramGateway
    val notifier: Notifier = TelegramNotifier(config.ownerChatId) { gateway.bot }

    // --- feature: case ---------------------------------------------------
    val cases: CaseRepository = SqliteCaseRepository(database, clock)
    // The client repo is shared by both modules: the checkpoint refreshes a
    // client's last-contact date on close, so it is built before the case module.
    val clientRepo: ClientRepository = SqliteClientRepository(database, clock)
    val dates = RussianDate(clock, config.displayZone)
    val view = CaseView(dates)
    val digest = MorningDigest(cases, SqliteDigestLog(database), notifier, clock, config.displayZone)

    // Optional Google Sheets backup export. A broken/misconfigured key must not
    // take the bot down, so a failed init just disables the export and logs it.
    // One sheet client, two tabs: cases and clients.
    val sheet: Spreadsheet? = if (config.sheetsEnabled) {
        runCatching { GoogleSheets(config.sheetsCredentialsFile!!, config.sheetId!!) }.getOrElse {
            log.error(it) { "Google Sheets export is configured but failed to start — export disabled" }
            null
        }
    } else {
        if (config.sheetId != null || config.sheetsCredentialsFile != null) {
            log.warn { "Sheets export needs BOTH GOOGLE_SHEET_ID and GOOGLE_CREDENTIALS_FILE — only one is set, export off" }
        }
        null
    }
    val sheetExport: SheetExport? = sheet?.let {
        SheetExport(
            ExportCases(cases, it, config.displayZone),
            ExportClients(clientRepo, cases, it, clock, config.displayZone),
            ExportDashboard(clientRepo, cases, it, clock, config.displayZone),
        )
    }

    val caseModule = CaseModule(
        checkpoint = CheckpointFlow(cases, clientRepo, dates, clock),
        callbacks = CaseCallbacks(cases, dates, view),
        commands = CaseCommands(cases, dates, view, clock),
        edit = CaseEdit(cases, view),
        actionEdit = ActionEdit(cases, dates, view),
        docs = CaseDocs(cases, view),
        payments = PaymentActions(cases, dates),
        digest = digest,
        timedDispatch = TimedReminderDispatch(cases, notifier, clock),
        sheetExport = sheetExport,
    )

    // --- feature: client (person) ----------------------------------------
    val clientView = ClientView(dates)
    val clientModule = ClientModule(
        clientRepo,
        cases,
        clientView,
        CaseUnderClientFlow(clientRepo, cases, dates),
        ClientEdit(clientRepo, cases, clientView),
    )

    val modules: List<FeatureModule> = listOf(caseModule, clientModule)

    // --- platform --------------------------------------------------------
    val conversations = SqliteConversationStore(database)
    val router = ConversationRouter(modules, conversations, clock, ownerConfigured = config.ownerChatId != null)
    val cleanup = ConversationCleanup(conversations, clock)

    gateway = TelegramGateway(config.botToken, config.ownerChatId, router)

    // A standalone scope: Bot.startPolling() returns and keeps the JVM alive on
    // its own thread, so scheduled jobs must NOT hang off a scope that dies when
    // main() returns.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("scheduler"))
    Scheduler(scope).start(modules.flatMap { it.jobs } + cleanup.job())

    gateway.start()
}
