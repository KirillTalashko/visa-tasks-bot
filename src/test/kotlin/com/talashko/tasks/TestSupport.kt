package com.talashko.tasks

import com.talashko.tasks.feature.case.model.Action
import com.talashko.tasks.feature.case.port.CaseRepository
import com.talashko.tasks.feature.case.port.Notifier
import com.talashko.tasks.feature.case.port.RowStyle
import com.talashko.tasks.feature.case.port.Spreadsheet
import com.talashko.tasks.shared.OutgoingMessage
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.ConversationState
import com.talashko.tasks.platform.conversation.ConversationStore
import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.Migrations
import com.talashko.tasks.platform.db.select
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * A clock the test drives by hand.
 *
 * This is why [Clock] is injected rather than called statically: "remind me in
 * three days" is testable in microseconds instead of in three days.
 */
class MutableClock(var instant: Instant) : Clock {
    override fun now(): Instant = instant

    fun advance(by: Duration) {
        instant += by
    }
}

/**
 * A migrated database in a fresh temp directory.
 *
 * A real file rather than `:memory:` on purpose: WAL, file permissions and the
 * directory-creation path are all things that only exist on disk, and they are
 * exactly the things that break on the server.
 */
class TestDatabase : AutoCloseable {
    private val directory: Path = Files.createTempDirectory("tasksbot-test")
    val database: Database = Database.open(directory.resolve("test.db").toString())

    init {
        runBlocking { Migrations.apply(database) }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    override fun close() {
        database.close()
        runCatching { directory.deleteRecursively() }
    }
}

/** A fixed, readable instant: 2026-09-15 12:00:00 UTC. */
val TEST_NOW: Instant = Instant.parse("2026-09-15T12:00:00Z")

/** Marks an action notified using its own remind_at as the expected value - the common test case. */
suspend fun CaseRepository.markSent(action: Action, at: Instant): Boolean =
    markNotified(action.id, action.remindAt, at)

/**
 * In-memory [ConversationStore] for engine tests: no database, so the router's
 * pure logic is exercised on its own.
 */
class FakeConversationStore : ConversationStore {
    private val states = mutableMapOf<ConversationKey, ConversationState>()
    private val subjects = mutableMapOf<Long, Pair<String, Instant>>()

    override suspend fun find(key: ConversationKey): ConversationState? = states[key]
    override suspend fun save(state: ConversationState) { states[state.key] = state }
    override suspend fun delete(key: ConversationKey) { states.remove(key) }
    override suspend fun activeSubject(chatId: Long): String? = subjects[chatId]?.first
    override suspend fun setActiveSubject(chatId: Long, subjectId: String, at: Instant) {
        subjects[chatId] = subjectId to at
    }
    override suspend fun clearActiveSubject(chatId: Long) { subjects.remove(chatId) }
    override suspend fun deleteStale(stateOlderThan: Instant, subjectOlderThan: Instant): Int {
        val removed = states.filterValues { it.updatedAt < stateOlderThan }.keys.toList()
        removed.forEach { states.remove(it) }
        subjects.entries.removeIf { it.value.second < subjectOlderThan }
        return removed.size
    }

    fun isEmpty(): Boolean = states.isEmpty()
}

/**
 * A [Notifier] that records what it was asked to send and can be told to fail,
 * so dispatch idempotency is testable without Telegram.
 */
class FakeNotifier(var deliver: Boolean = true) : Notifier {
    val sent = mutableListOf<OutgoingMessage>()
    var attempts = 0

    /** The plain text of everything delivered - the common thing tests assert on. */
    fun texts(): List<String> = sent.map { it.text }

    override suspend fun notifyOwner(message: OutgoingMessage): Boolean {
        attempts++
        if (deliver) sent += message
        return deliver
    }
}

/** A [Spreadsheet] that keeps the last grid per tab, so the export is testable without Google. */
class FakeSpreadsheet : Spreadsheet {
    /** Last grid written to each tab. */
    val gridByTab = mutableMapOf<String, List<List<String>>>()

    /** Last row styles written to each tab (aligned to that tab's data rows). */
    val stylesByTab = mutableMapOf<String, List<RowStyle>>()

    var writes = 0
        private set

    /** The last grid written to ANY tab - convenience for single-tab tests. */
    val rows: List<List<String>> get() = gridByTab.values.lastOrNull() ?: emptyList()

    fun rowsOf(tab: String): List<List<String>> = gridByTab[tab] ?: emptyList()

    fun stylesOf(tab: String): List<RowStyle> = stylesByTab[tab] ?: emptyList()

    override suspend fun replace(tab: String, rows: List<List<String>>, rowStyles: List<RowStyle>) {
        gridByTab[tab] = rows
        stylesByTab[tab] = rowStyles
        writes++
    }
}

/**
 * The query plan for [sql], flattened to one line.
 *
 * Asserting on a plan rather than on a duration keeps the check meaningful on
 * a laptop and on a 1-vCPU VPS alike: what matters is that the planner reaches
 * for the index, not how many milliseconds this particular machine took.
 */
suspend fun Database.explain(sql: String): String = read { conn ->
    conn.select("EXPLAIN QUERY PLAN $sql") { it.getString("detail") }
}.joinToString(" | ")
