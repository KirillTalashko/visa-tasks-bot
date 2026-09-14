package com.talashko.tasks.tools

import com.talashko.tasks.feature.case.adapter.persistence.SqliteCaseRepository
import com.talashko.tasks.feature.case.adapter.sheets.GoogleSheets
import com.talashko.tasks.feature.case.usecase.ExportCases
import com.talashko.tasks.platform.db.Database
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlin.time.Clock

/**
 * One-shot CLI export to Google Sheets, for verifying the Sheets integration
 * (credentials, sharing, tab creation) end to end WITHOUT the bot or Telegram.
 * Reads the same env the bot uses:
 *
 *   java -cp build/libs/tasks-bot-all.jar com.talashko.tasks.tools.ExportOnceKt
 *
 * It only READS the case database (export is read-only), so it is safe to run
 * while the bot is up - SQLite WAL allows a second reader.
 */
fun main(): Unit = runBlocking {
    val sheetId = requireNotNull(System.getenv("GOOGLE_SHEET_ID")) { "GOOGLE_SHEET_ID not set" }
    val keyFile = requireNotNull(System.getenv("GOOGLE_CREDENTIALS_FILE")) { "GOOGLE_CREDENTIALS_FILE not set" }
    val dbPath = System.getenv("DB_PATH") ?: "data/tasks.db"
    val zone = TimeZone.of(System.getenv("TZ_DISPLAY") ?: "America/Sao_Paulo")

    val database = Database.open(dbPath)
    try {
        val cases = SqliteCaseRepository(database, Clock.System)
        val sheet = GoogleSheets(keyFile, sheetId)
        val n = ExportCases(cases, sheet, zone).invoke()
        println("EXPORT_OK: wrote $n case row(s) to sheet $sheetId")
    } finally {
        database.close()
    }
}
