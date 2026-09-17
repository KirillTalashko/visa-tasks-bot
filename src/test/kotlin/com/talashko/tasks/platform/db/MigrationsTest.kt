package com.talashko.tasks.platform.db

import com.talashko.tasks.TestDatabase
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MigrationsTest {

    @Test
    fun `declared migration list matches the files on disk`() {
        // The runner uses a hardcoded list because directory scanning silently
        // finds nothing inside a fat jar. This test is the other half of that
        // trade: forget to register a file and the build fails, not the deploy.
        val directory = Path.of("src/main/resources/db/migration")
        assertTrue(Files.isDirectory(directory), "migration directory not found at ${directory.toAbsolutePath()}")

        val onDisk = Files.list(directory).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.endsWith(".sql") }.sorted().toList()
        }
        assertEquals(onDisk, Migrations.declaredFiles().sorted())
    }

    @Test
    fun `applies every migration and records it`(): Unit = runBlocking {
        TestDatabase().use { fixture ->
            val versions = fixture.database.read { conn ->
                conn.select("SELECT version, name FROM schema_version ORDER BY version") { rs ->
                    rs.getInt("version") to rs.getString("name")
                }
            }
            assertEquals(
                listOf(
                    1 to "V1__cases.sql",
                    2 to "V2__conversations.sql",
                    3 to "V3__action_time.sql",
                    4 to "V4__clients.sql",
                    5 to "V5__action_is_payment.sql",
                ),
                versions,
            )

            val tables = fixture.database.read { conn ->
                conn.select("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name") {
                    it.getString("name")
                }
            }
            for (expected in listOf("cases", "actions", "documents", "digest_log", "conversation_state", "active_subject", "clients")) {
                assertContains(tables, expected)
            }
        }
    }

    @Test
    fun `running migrations twice changes nothing`(): Unit = runBlocking {
        TestDatabase().use { fixture ->
            val before = fixture.database.read { conn ->
                conn.select("SELECT version, applied_at FROM schema_version ORDER BY version") { rs ->
                    rs.getInt("version") to rs.getLong("applied_at")
                }
            }

            Migrations.apply(fixture.database)

            val after = fixture.database.read { conn ->
                conn.select("SELECT version, applied_at FROM schema_version ORDER BY version") { rs ->
                    rs.getInt("version") to rs.getLong("applied_at")
                }
            }
            // Identical applied_at proves nothing was re-run, not merely that
            // the end state happens to look the same.
            assertEquals(before, after)
        }
    }

    @Test
    fun `refuses to start when an applied migration was edited afterwards`(): Unit = runBlocking {
        TestDatabase().use { fixture ->
            fixture.database.transaction { conn ->
                conn.update("UPDATE schema_version SET checksum = 'tampered' WHERE version = 1")
            }

            val error = assertFailsWith<IllegalStateException> {
                Migrations.apply(fixture.database)
            }
            assertContains(error.message.orEmpty(), "modified after it had been applied")
        }
    }

    @Test
    fun `refuses to start against a database from a newer build`(): Unit = runBlocking {
        TestDatabase().use { fixture ->
            fixture.database.transaction { conn ->
                conn.update(
                    "INSERT INTO schema_version(version, name, checksum, applied_at) VALUES (?, ?, ?, ?)",
                    99L, "V99__from_the_future.sql", "x", 0L,
                )
            }

            val error = assertFailsWith<IllegalStateException> {
                Migrations.apply(fixture.database)
            }
            assertContains(error.message.orEmpty(), "newer schema")
        }
    }

    @Test
    fun `splits statements without being fooled by semicolons in comments`() {
        // Not hypothetical: V1__cases.sql contains "impossible in pure SQL; the
        // folding must happen in Kotlin" inside a comment. A naive split on ';'
        // cuts that CREATE TABLE in half and applies a truncated schema.
        val sql = """
            -- a comment; with a semicolon
            CREATE TABLE a (x TEXT NOT NULL DEFAULT 'lit;eral') STRICT;
            /* block; comment */
            CREATE TABLE b (y INTEGER) STRICT;
        """.trimIndent()

        val statements = Migrations.splitStatements(sql)

        assertEquals(2, statements.size, "got: $statements")
        assertContains(statements[0], "CREATE TABLE a")
        assertContains(statements[0], "'lit;eral'")
        assertContains(statements[1], "CREATE TABLE b")
    }

    @Test
    fun `keeps escaped quotes inside string literals`() {
        val statements = Migrations.splitStatements("SELECT 'it''s fine; really' AS x;")
        assertEquals(1, statements.size)
        assertContains(statements[0], "'it''s fine; really'")
    }

    @Test
    fun `rejects trigger bodies rather than mis-splitting them`() {
        // BEGIN ... END contains semicolons that do not end a statement. Rather
        // than silently produce garbage, the runner refuses.
        assertFailsWith<IllegalArgumentException> {
            Migrations.splitStatements("CREATE TRIGGER t AFTER INSERT ON a BEGIN UPDATE a SET x=1; END;")
        }
    }
}
