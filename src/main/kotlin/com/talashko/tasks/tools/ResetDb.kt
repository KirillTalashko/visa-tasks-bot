package com.talashko.tasks.tools

import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.Migrations
import com.talashko.tasks.platform.db.update
import kotlinx.coroutines.runBlocking

/**
 * Wipes ALL data from the case database - a clean slate for testing before the
 * real deploy. Keeps the schema (and its migration history); only the rows go.
 *
 *   java -cp build/libs/tasks-bot-all.jar com.talashko.tasks.tools.ResetDbKt wipe
 *
 * Requires the literal argument "wipe" so it cannot fire by accident. STOP THE
 * BOT first: it holds the database open, and a second writer would either block
 * or clash. Reads DB_PATH the same way the bot does (default data/tasks.db).
 */
fun main(args: Array<String>): Unit = runBlocking {
    val dbPath = System.getenv("DB_PATH") ?: "data/tasks.db"
    if (args.firstOrNull() != "wipe") {
        println("This DELETES ALL DATA in '$dbPath'.")
        println("Re-run with the argument 'wipe' to confirm (and stop the bot first):")
        println("  java -cp build/libs/tasks-bot-all.jar com.talashko.tasks.tools.ResetDbKt wipe")
        return@runBlocking
    }

    val database = Database.open(dbPath)
    try {
        // Ensure the schema exists first, so this also works on a fresh/empty file.
        Migrations.apply(database)
        val (cases, actions, docs) = database.transaction { conn ->
            // Children first (cases would cascade, but be explicit and independent
            // of the foreign-keys pragma), then the standalone tables.
            val d = conn.update("DELETE FROM documents")
            val a = conn.update("DELETE FROM actions")
            val c = conn.update("DELETE FROM cases")
            conn.update("DELETE FROM conversation_state")
            conn.update("DELETE FROM active_subject")
            conn.update("DELETE FROM digest_log")
            Triple(c, a, d)
        }
        println("RESET_OK: cleared $cases case(s), $actions action(s), $docs document(s), plus conversations & digest log")
    } finally {
        database.close()
    }
}
