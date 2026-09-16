package com.talashko.tasks.feature.case.adapter.sheets

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.sheets.v4.Sheets
import com.google.api.services.sheets.v4.SheetsScopes
import com.google.api.services.sheets.v4.model.AddSheetRequest
import com.google.api.services.sheets.v4.model.BatchUpdateSpreadsheetRequest
import com.google.api.services.sheets.v4.model.CellData
import com.google.api.services.sheets.v4.model.CellFormat
import com.google.api.services.sheets.v4.model.ClearValuesRequest
import com.google.api.services.sheets.v4.model.Color
import com.google.api.services.sheets.v4.model.GridRange
import com.google.api.services.sheets.v4.model.RepeatCellRequest
import com.google.api.services.sheets.v4.model.Request
import com.google.api.services.sheets.v4.model.SheetProperties
import com.google.api.services.sheets.v4.model.ValueRange
import com.google.auth.http.HttpCredentialsAdapter
import com.google.auth.oauth2.GoogleCredentials
import com.talashko.tasks.feature.case.port.RowColor
import com.talashko.tasks.feature.case.port.Spreadsheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream

/**
 * Writes the export to a real Google Sheet through the official client, authing
 * as a service account. It is NOT unit-tested: it needs live Google credentials,
 * so it is the deliberately-thin, isolated edge - the row-building and the whole
 * export flow are tested through the export use cases (`ExportCases`,
 * `ExportClients`) against a fake [Spreadsheet], exactly as the Telegram notifier is.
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

    override suspend fun replace(tab: String, rows: List<List<String>>, rowColors: List<RowColor>) {
        withContext(Dispatchers.IO) {
            // A fresh spreadsheet's only tab is "Sheet1" (or "Лист1" in a Russian
            // locale), never ours, so the range "<tab>!A1" would fail to parse.
            // Create the tab on first use so the operator only has to share a
            // blank sheet - no manual renaming.
            val sheetId = ensureTab(tab)

            // Clear the whole tab first, so a shrink (a row removed) leaves no
            // stale rows below the fresh data, then write the grid at A1.
            service.spreadsheets().values()
                .clear(spreadsheetId, tab, ClearValuesRequest())
                .execute()

            val values = rows.map { row -> row.map { it as Any } }
            service.spreadsheets().values()
                .update(spreadsheetId, "$tab!A1", ValueRange().setValues(values))
                .setValueInputOption("RAW")
                .execute()

            // Values clear() does NOT clear cell formatting, so a re-categorized or
            // removed client would keep its old tint. Reset every data row to white,
            // then paint the current ones, in one batch.
            if (rowColors.isNotEmpty()) {
                colorRows(sheetId, rowColors, columns = rows.firstOrNull()?.size ?: 0)
            }
        }
    }

    /** Adds the [tab] if the spreadsheet does not have it yet; returns its numeric sheetId. */
    private fun ensureTab(tab: String): Int {
        val meta = service.spreadsheets().get(spreadsheetId).execute()
        meta.sheets.orEmpty().firstOrNull { it.properties?.title == tab }?.let { return it.properties.sheetId }

        val addSheet = AddSheetRequest().setProperties(SheetProperties().setTitle(tab))
        val response = service.spreadsheets()
            .batchUpdate(spreadsheetId, BatchUpdateSpreadsheetRequest().setRequests(listOf(Request().setAddSheet(addSheet))))
            .execute()
        return response.replies[0].addSheet.properties.sheetId
    }

    /**
     * Paints each data row its [RowColor]. One reset request whitens every row
     * below the header (clearing stale tint from a prior export), then one request
     * per non-white row; later requests win, so the order is reset-then-paint.
     */
    private fun colorRows(sheetId: Int, rowColors: List<RowColor>, columns: Int) {
        val requests = mutableListOf(fillRequest(sheetId, startRow = 1, endRow = null, columns, WHITE))
        rowColors.forEachIndexed { i, color ->
            val rgb = rgb(color) ?: return@forEachIndexed
            // Data row i lives at grid row i + 1 (the header is grid row 0).
            requests += fillRequest(sheetId, startRow = i + 1, endRow = i + 2, columns, rgb)
        }
        service.spreadsheets()
            .batchUpdate(spreadsheetId, BatchUpdateSpreadsheetRequest().setRequests(requests))
            .execute()
    }

    private fun fillRequest(sheetId: Int, startRow: Int, endRow: Int?, columns: Int, color: Color): Request {
        val range = GridRange()
            .setSheetId(sheetId)
            .setStartRowIndex(startRow)
            .setStartColumnIndex(0)
            .setEndColumnIndex(columns)
        if (endRow != null) range.endRowIndex = endRow
        return Request().setRepeatCell(
            RepeatCellRequest()
                .setRange(range)
                .setCell(CellData().setUserEnteredFormat(CellFormat().setBackgroundColor(color)))
                .setFields("userEnteredFormat.backgroundColor"),
        )
    }

    private companion object {
        val WHITE = color(1.0, 1.0, 1.0)

        // Google Sheets' own light "conditional-format" fills, so text stays readable.
        fun rgb(c: RowColor): Color? = when (c) {
            RowColor.NONE -> null
            RowColor.GREEN -> color(0.718, 0.882, 0.804) // #B7E1CD
            RowColor.YELLOW -> color(1.0, 0.949, 0.800) // #FFF2CC
            RowColor.ORANGE -> color(0.988, 0.898, 0.804) // #FCE5CD
            RowColor.RED -> color(0.957, 0.800, 0.800) // #F4CCCC
        }

        fun color(r: Double, g: Double, b: Double): Color =
            Color().setRed(r.toFloat()).setGreen(g.toFloat()).setBlue(b.toFloat())
    }
}
