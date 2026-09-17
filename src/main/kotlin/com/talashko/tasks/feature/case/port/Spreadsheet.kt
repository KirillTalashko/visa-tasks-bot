package com.talashko.tasks.feature.case.port

/**
 * A one-way sink for the backup export: a table rendered as rows, pushed out to a
 * named tab for viewing. Declared here in the domain so the export use cases never
 * learn that Google Sheets exists - the concrete client lives in an adapter
 * (`adapter/sheets`), and a test drives a fake.
 *
 * `suspend` because the only real implementation blocks on a network round-trip.
 */
interface Spreadsheet {
    /**
     * Replaces the ENTIRE [tab] with [rows] (row 0 is the header). A full
     * overwrite, not an append: a tab mirrors the database, so a deleted or
     * changed row must not linger. Idempotent by construction.
     *
     * [rowStyles] optionally styles the DATA rows (index i styles the i-th data
     * row, i.e. the row just after the header); an empty list means no styling,
     * and any leftover formatting from a previous export is reset. The adapter
     * maps the semantic [RowStyle] to a concrete fill/weight, so this layer never
     * names an RGB.
     */
    suspend fun replace(tab: String, rows: List<List<String>>, rowStyles: List<RowStyle> = emptyList())
}

/**
 * How a row should read (feature-case.md, the /client analytics): the recency
 * tints for the clients tab, plus [HEADER] for a dashboard section title. Semantic,
 * not visual - the spreadsheet adapter owns the actual colors and weight.
 */
enum class RowStyle { NONE, GREEN, YELLOW, ORANGE, RED, HEADER }
