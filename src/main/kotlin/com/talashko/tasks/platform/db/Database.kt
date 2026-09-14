package com.talashko.tasks.platform.db

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import kotlin.time.Instant

private val log = KotlinLogging.logger {}

/**
 * The one and only door to SQLite.
 *
 * Design notes, each of them load-bearing:
 *
 * 1. ONE connection, serialized by a [Mutex]. SQLite allows a single writer at
 *    a time; a pool would only produce SQLITE_BUSY for a bot with one user.
 *
 * 2. The `block` handed to [read] and [transaction] is NOT a suspend function.
 *    That is deliberate: a Kotlin Mutex is not reentrant, so a nested call
 *    would deadlock forever. Making the block non-suspending means nested
 *    repository calls do not compile, and the deadlock cannot be written.
 *
 * 3. Blocking JDBC always runs on [Dispatchers.IO], never on the polling thread.
 */
class Database private constructor(private val connection: Connection) : AutoCloseable {

    private val mutex = Mutex()

    /** Read-only access. Still serialized: one connection, one caller at a time. */
    suspend fun <T> read(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { block(connection) }
    }

    /**
     * Runs [block] inside `BEGIN IMMEDIATE` .. `COMMIT`, rolling back on any throw.
     *
     * IMMEDIATE rather than the JDBC default (DEFERRED): a deferred transaction
     * takes the write lock only at the first write, so it can fail halfway
     * through with SQLITE_BUSY. IMMEDIATE takes it up front and fails fast.
     */
    suspend fun <T> transaction(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                val result = block(connection)
                // COMMIT is INSIDE the try on purpose. If it throws and no
                // ROLLBACK follows, this one shared connection stays inside an
                // open transaction and every later write fails at BEGIN - the
                // bot then looks alive while recording nothing.
                connection.createStatement().use { it.execute("COMMIT") }
                result
            } catch (e: Throwable) {
                // A failing rollback must not mask the original exception. It
                // often "fails" harmlessly with "no transaction is active",
                // because SQLite already rolled back on its own - hence warn.
                runCatching { connection.createStatement().use { it.execute("ROLLBACK") } }
                    .onFailure { log.warn(it) { "ROLLBACK after a failed transaction" } }
                throw e
            }
        }
    }

    override fun close() {
        runCatching {
            // Lets SQLite refresh query-planner statistics if it thinks they are
            // stale. Cheap, and it is the documented way to keep plans sane as a
            // table grows. A no-op when there is nothing to do.
            connection.createStatement().use { it.execute("PRAGMA optimize") }
        }.onFailure { log.warn(it) { "PRAGMA optimize on shutdown failed" } }
        connection.close()
    }

    companion object {
        /**
         * Opens [path], creating the parent directory if needed, and applies the
         * pragmas this application depends on.
         */
        fun open(path: String): Database {
            val file = Paths.get(path).toAbsolutePath()
            file.parent?.let { Files.createDirectories(it) }

            val connection = DriverManager.getConnection("jdbc:sqlite:$file")
            try {
                connection.configure()
            } catch (e: Throwable) {
                connection.close()
                throw e
            }
            return Database(connection)
        }

        private fun Connection.configure() {
            // Every pragma below is per-connection unless noted. They are applied
            // outside any transaction on purpose: PRAGMA foreign_keys is silently
            // ignored inside one (verified on 3.53.4).
            check(autoCommit) { "pragmas must be applied outside a transaction" }

            createStatement().use { st ->
                // Wait instead of failing instantly if the file is locked - e.g.
                // when sqlite3 CLI is poking at the database on the server.
                st.execute("PRAGMA busy_timeout = 5000")

                // WAL is a property of the FILE, not the connection: set once,
                // remembered forever. Readers no longer block the writer, which
                // is what makes it safe to inspect the live database over SSH.
                st.execute("PRAGMA journal_mode = WAL")

                // With WAL, NORMAL means a commit is durable against process
                // death and only risks the last transactions on an OS crash or
                // power cut. On a $22/year VPS that trade is worth taking; the
                // alternative is an fsync per reminder.
                st.execute("PRAGMA synchronous = NORMAL")

                // OFF by default in SQLite - meaning every REFERENCES clause and
                // every ON DELETE CASCADE in the schema would be decoration.
                st.execute("PRAGMA foreign_keys = ON")

                // Sorting and temp b-trees stay in RAM. Our temp sets are a
                // handful of rows; this never approaches the 256 MB heap cap.
                st.execute("PRAGMA temp_store = MEMORY")
            }

            // Applying a pragma and assuming it took effect is how silent data
            // corruption starts. Read them back.
            val journalMode = queryString("PRAGMA journal_mode")
            val foreignKeys = queryString("PRAGMA foreign_keys")
            check(foreignKeys == "1") {
                "PRAGMA foreign_keys did not take effect (got '$foreignKeys') - " +
                    "ON DELETE CASCADE would silently do nothing"
            }
            if (journalMode != "wal") {
                // Not fatal: the app is correct in rollback-journal mode too,
                // it just loses reader/writer concurrency.
                log.warn { "journal_mode is '$journalMode', expected 'wal'" }
            }

            log.info {
                "SQLite ${queryString("SELECT sqlite_version()")} opened: " +
                    "journal_mode=$journalMode, foreign_keys=$foreignKeys"
            }
        }

        private fun Connection.queryString(sql: String): String? =
            createStatement().use { st ->
                st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }
            }
    }
}

// --- Small JDBC helpers -----------------------------------------------------
//
// Not a mapping layer and not an ORM: just enough to stop every repository
// method from drowning in try/finally and index arithmetic. Row -> model stays
// hand-written in the repository, per architecture.md.

/** Runs a query and maps every row. */
fun <T> Connection.select(sql: String, vararg params: Any?, row: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { st ->
        st.bind(params)
        st.executeQuery().use { rs ->
            buildList { while (rs.next()) add(row(rs)) }
        }
    }

/** Runs a query expected to match at most one row. */
fun <T> Connection.selectOne(sql: String, vararg params: Any?, row: (ResultSet) -> T): T? =
    prepareStatement(sql).use { st ->
        st.bind(params)
        st.executeQuery().use { rs -> if (rs.next()) row(rs) else null }
    }

/** Runs INSERT/UPDATE/DELETE and returns the number of affected rows. */
fun Connection.update(sql: String, vararg params: Any?): Int =
    prepareStatement(sql).use { st ->
        st.bind(params)
        st.executeUpdate()
    }

/** Runs an INSERT and returns the generated rowid. */
fun Connection.insertReturningId(sql: String, vararg params: Any?): Long =
    prepareStatement(sql).use { st ->
        st.bind(params)
        st.executeUpdate()
        st.generatedKeys.use { keys ->
            check(keys.next()) { "INSERT produced no generated key: $sql" }
            keys.getLong(1)
        }
    }

/**
 * Binds parameters positionally, translating the handful of types this project
 * actually stores. Anything else is a programming error and says so loudly
 * rather than being silently serialized by the driver.
 */
private fun PreparedStatement.bind(params: Array<out Any?>) {
    params.forEachIndexed { i, value ->
        val index = i + 1
        when (value) {
            null -> setNull(index, Types.NULL)
            is Long -> setLong(index, value)
            is Int -> setInt(index, value)
            is String -> setString(index, value)
            // SQLite has no boolean type; the schema stores 0/1 with a CHECK.
            is Boolean -> setInt(index, if (value) 1 else 0)
            // Always epoch SECONDS, UTC - the single time representation in the
            // database. Formatting to TZ_DISPLAY happens in Kotlin.
            is Instant -> setLong(index, value.epochSeconds)
            is Enum<*> -> setString(index, value.name)
            else -> error("Unsupported SQL parameter type: ${value::class.qualifiedName}")
        }
    }
}

/**
 * Rounds an instant down to the precision the database actually stores.
 *
 * Timestamps are written as epoch SECONDS, so a value carrying milliseconds
 * comes back different from the object that was written. Truncating on the way
 * in keeps "the model in memory" and "the row on disk" the same value, which
 * is what makes a round-trip comparison mean anything.
 */
fun Instant.toStoredPrecision(): Instant = Instant.fromEpochSeconds(epochSeconds)

/** Reads an epoch-seconds column as an [Instant]. */
fun ResultSet.getInstant(column: String): Instant = Instant.fromEpochSeconds(getLong(column))

/** Reads a nullable epoch-seconds column. */
fun ResultSet.getInstantOrNull(column: String): Instant? {
    val seconds = getLong(column)
    // JDBC returns 0 for SQL NULL, so wasNull() is the only honest check.
    return if (wasNull()) null else Instant.fromEpochSeconds(seconds)
}

/** Reads a 0/1 column as a Boolean. */
fun ResultSet.getBoolean0or1(column: String): Boolean = getInt(column) != 0
