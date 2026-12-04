package com.talashko.tasks.platform.db

import io.github.oshai.kotlinlogging.KotlinLogging
import java.security.MessageDigest
import java.sql.Connection
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * Applies versioned SQL migrations from `resources/db/migration`.
 *
 * Deliberately hand-rolled - Flyway would drag in a dependency heavier than
 * this whole bot, and the requirements here fit in one file.
 */
object Migrations {

    /**
     * Every migration, in the order they are applied.
     *
     * An explicit list, not a directory scan. Enumerating a classpath directory
     * works when running from the IDE and silently returns nothing inside a fat
     * jar, where a "directory" is not a real entry - a bug that only shows up in
     * production, which is the worst place to find it. MigrationsTest asserts
     * this list matches the files on disk, so a forgotten entry fails the build
     * instead of the deploy.
     */
    private val FILES = listOf(
        "V1__cases.sql",
        "V2__conversations.sql",
        "V3__action_time.sql",
        "V4__clients.sql",
        "V5__action_is_payment.sql",
    )

    private val NAME_FORMAT = Regex("""^V(\d+)__[A-Za-z0-9_]+\.sql$""")

    private data class Migration(val version: Int, val name: String, val sql: String, val checksum: String)

    suspend fun apply(db: Database) {
        val migrations = load()

        db.transaction { conn ->
            conn.createStatement().use {
                it.execute(
                    """
                    CREATE TABLE IF NOT EXISTS schema_version (
                        version    INTEGER NOT NULL PRIMARY KEY,
                        name       TEXT    NOT NULL,
                        checksum   TEXT    NOT NULL,
                        applied_at INTEGER NOT NULL
                    ) STRICT
                    """.trimIndent(),
                )
            }
        }

        val applied = db.read { conn ->
            conn.select("SELECT version, name, checksum FROM schema_version") { rs ->
                Triple(rs.getInt("version"), rs.getString("name"), rs.getString("checksum"))
            }.associateBy { it.first }
        }

        // A version recorded in the database but missing from FILES means the
        // running jar is older than the database it was pointed at. Migrating
        // "backwards" would corrupt data, so refuse instead.
        val unknown = applied.keys - migrations.map { it.version }.toSet()
        check(unknown.isEmpty()) {
            "Database is at a newer schema than this build knows about: " +
                "version(s) ${unknown.sorted().joinToString()} are applied but have no migration file. " +
                "Deploy the matching (newer) jar."
        }

        var count = 0
        for (migration in migrations) {
            val previous = applied[migration.version]
            if (previous != null) {
                // A file edited after it was applied means the database in front
                // of us is not what the file says it is. For a solo project the
                // temptation is to warn and move on; that is exactly how two
                // machines silently diverge. Fail.
                check(previous.third == migration.checksum) {
                    "Migration ${migration.name} was modified after it had been applied " +
                        "(recorded checksum ${previous.third}, file checksum ${migration.checksum}). " +
                        "Write a new migration instead of editing an applied one."
                }
                continue
            }

            // One transaction per migration: SQLite supports transactional DDL,
            // so a crash mid-file leaves the database untouched rather than half
            // migrated. The version row is written in the SAME transaction as
            // the statements it describes - that is what makes it a fact rather
            // than a hope.
            db.transaction { conn ->
                for (statement in splitStatements(migration.sql)) {
                    try {
                        conn.createStatement().use { it.execute(statement) }
                    } catch (e: Exception) {
                        throw IllegalStateException(
                            "Migration ${migration.name} failed on statement:\n$statement",
                            e,
                        )
                    }
                }
                conn.update(
                    "INSERT INTO schema_version(version, name, checksum, applied_at) VALUES (?, ?, ?, ?)",
                    migration.version.toLong(),
                    migration.name,
                    migration.checksum,
                    Clock.System.now(),
                )
            }
            log.info { "Applied migration ${migration.name}" }
            count++
        }

        if (count == 0) {
            log.info { "Schema up to date at version ${migrations.lastOrNull()?.version ?: 0}" }
        }
    }

    private fun load(): List<Migration> {
        val migrations = FILES.map { name ->
            val match = NAME_FORMAT.matchEntire(name)
                ?: error("Migration file name '$name' does not match V<number>__<name>.sql")

            val stream = Migrations::class.java.getResourceAsStream("/db/migration/$name")
                ?: error("Migration '$name' is listed but missing from resources/db/migration")
            val raw = stream.use { it.readBytes().toString(Charsets.UTF_8) }

            // Normalize line endings BEFORE hashing. Git checks these files out
            // with CRLF on Windows and LF on the Linux server; without this the
            // same migration would have two different checksums and the server
            // would refuse to start.
            val sql = raw.replace("\r\n", "\n")

            Migration(
                version = match.groupValues[1].toInt(),
                name = name,
                sql = sql,
                checksum = sha256(sql),
            )
        }.sortedBy { it.version }

        val duplicates = migrations.groupBy { it.version }.filterValues { it.size > 1 }
        check(duplicates.isEmpty()) {
            "Duplicate migration version(s): " +
                duplicates.values.joinToString { group -> group.joinToString(" and ") { it.name } }
        }
        return migrations
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Splits a migration file into individual statements.
     *
     * Necessary because `Statement.execute()` on sqlite-jdbc runs only the FIRST
     * statement of a multi-statement string and reports success - verified on
     * 3.53.4.0, where a two-table file quietly produced one table. Splitting by
     * hand keeps that failure impossible and makes the failing statement
     * printable when something does go wrong.
     *
     * Handles string literals, `--` line comments and block comments. It does
     * NOT handle `BEGIN ... END` bodies (triggers), which is why those are
     * rejected outright rather than mis-split.
     */
    internal fun splitStatements(sql: String): List<String> {
        require(!sql.contains("CREATE TRIGGER", ignoreCase = true)) {
            "This migration runner cannot split trigger bodies (BEGIN ... END). " +
                "Add trigger support here before using one."
        }

        val statements = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                // String literal: copy verbatim, '' is an escaped quote.
                c == '\'' -> {
                    current.append(c)
                    i++
                    while (i < sql.length) {
                        current.append(sql[i])
                        if (sql[i] == '\'') {
                            if (i + 1 < sql.length && sql[i + 1] == '\'') {
                                current.append(sql[i + 1])
                                i += 2
                                continue
                            }
                            i++
                            break
                        }
                        i++
                    }
                }

                c == '-' && sql.getOrNull(i + 1) == '-' -> {
                    while (i < sql.length && sql[i] != '\n') i++
                }

                c == '/' && sql.getOrNull(i + 1) == '*' -> {
                    i += 2
                    while (i < sql.length && !(sql[i] == '*' && sql.getOrNull(i + 1) == '/')) i++
                    i += 2
                }

                c == ';' -> {
                    statements.add(current.toString())
                    current.clear()
                    i++
                }

                else -> {
                    current.append(c)
                    i++
                }
            }
        }
        statements.add(current.toString())

        return statements.map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Exposed for the test that checks [FILES] against the files on disk. */
    internal fun declaredFiles(): List<String> = FILES
}
