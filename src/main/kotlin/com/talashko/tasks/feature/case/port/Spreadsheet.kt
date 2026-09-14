package com.talashko.tasks.feature.case.port

/**
 * A one-way sink for the backup export: the whole case table, rendered as rows,
 * pushed out for viewing. Declared here in the domain so the export use case
 * never learns that Google Sheets exists - the concrete client lives in an
 * adapter (`adapter/sheets`), and a test drives a fake.
 *
 * `suspend` because the only real implementation blocks on a network round-trip.
 */
interface Spreadsheet {
    /**
     * Replaces the ENTIRE sheet with [rows] (row 0 is the header). A full
     * overwrite, not an append: the sheet is a mirror of the database, so a
     * deleted or changed case must not linger. Idempotent by construction -
     * running it twice leaves the same sheet.
     */
    suspend fun replace(rows: List<List<String>>)
}
