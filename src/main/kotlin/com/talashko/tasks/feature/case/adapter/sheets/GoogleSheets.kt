package com.talashko.tasks.feature.case.adapter.sheets

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.sheets.v4.Sheets
import com.google.api.services.sheets.v4.SheetsScopes
import com.google.api.services.sheets.v4.model.AddSheetRequest
import com.google.api.services.sheets.v4.model.BatchUpdateSpreadsheetRequest
import com.google.api.services.sheets.v4.model.ClearValuesRequest
import com.google.api.services.sheets.v4.model.Request
import com.google.api.services.sheets.v4.model.SheetProperties
import com.google.api.services.sheets.v4.model.ValueRange
import com.google.auth.http.HttpCredentialsAdapter
import com.google.auth.oauth2.GoogleCredentials
import com.talashko.tasks.feature.case.port.Spreadsheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream

/**
 * Writes the export to a real Google Sheet through the official client, authing
 * as a service account. It is NOT unit-tested: it needs live Google credentials,
 * so it is the deliberately-thin, isolated edge - the row-building and the whole
 * export flow are tested through [com.talashko.tasks.feature.case.usecase.ExportCases]
 * against a fake [Spreadsheet], exactly as the Telegram notifier is.
 *
 * Setup, once, on the server (deploy-vps.md section on Sheets):
 *  1. a Google Cloud project with the Sheets API enabled;
 *  2. a service account, its JSON key placed at GOOGLE_CREDENTIALS_FILE (mode 600);
 *  3. the target spreadsheet SHARED with the service account's email as Editor.
 * Constructing this throws if the transport or the key cannot be read - the
 * composition root catches that and simply leaves the export off.
 */
class GoogleSheets(
    credentialsFile: String,
    private val spreadsheetId: String,
    private val sheetName: String = "Cases",
) : Spreadsheet {

    private val service: Sheets = run {
        val credentials = FileInputStream(credentialsFile).use {
            GoogleCredentials.fromStream(it).createScoped(listOf(SheetsScopes.SPREADSHEETS))
        }
        Sheets.Builder(
            GoogleNetHttpTransport.newTrustedTransport(),
            GsonFactory.getDefaultInstance(),
            HttpCredentialsAdapter(credentials),
        ).setApplicationName("visa-tasks-bot").build()
    }

    override suspend fun replace(rows: List<List<String>>) {
        withContext(Dispatchers.IO) {
            // A fresh spreadsheet's only tab is "Sheet1" (or "Лист1" in a Russian
            // locale), never "Cases", so range "Cases!A1" would fail to parse.
            // Create the tab on first use so the operator only has to share a
            // blank sheet - no manual renaming.
            ensureTab()

            // Clear the whole tab first, so a shrink (a case removed) leaves no
            // stale rows below the fresh data, then write the grid at A1.
            service.spreadsheets().values()
                .clear(spreadsheetId, sheetName, ClearValuesRequest())
                .execute()

            val values = rows.map { row -> row.map { it as Any } }
            service.spreadsheets().values()
                .update(spreadsheetId, "$sheetName!A1", ValueRange().setValues(values))
                .setValueInputOption("RAW")
                .execute()
        }
    }

    /** Adds the [sheetName] tab if the spreadsheet does not have it yet. */
    private fun ensureTab() {
        val meta = service.spreadsheets().get(spreadsheetId).execute()
        val present = meta.sheets.orEmpty().any { it.properties?.title == sheetName }
        if (present) return
        val addSheet = AddSheetRequest().setProperties(SheetProperties().setTitle(sheetName))
        service.spreadsheets()
            .batchUpdate(spreadsheetId, BatchUpdateSpreadsheetRequest().setRequests(listOf(Request().setAddSheet(addSheet))))
            .execute()
    }
}
