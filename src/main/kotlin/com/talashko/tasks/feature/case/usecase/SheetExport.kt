package com.talashko.tasks.feature.case.usecase

/**
 * Runs the whole Google Sheets backup: the cases tab, the clients tab, and the
 * dashboard, in that order. One thing to schedule and one thing to call from
 * /export, so the module holds a single nullable instead of three that are always
 * configured together.
 *
 * Sheets-free itself - it only composes the three use cases, each of which writes
 * through the [com.talashko.tasks.feature.case.port.Spreadsheet] port.
 */
class SheetExport(
    private val cases: ExportCases,
    private val clients: ExportClients,
    private val dashboard: ExportDashboard,
) {
    /** Returns a short Russian summary of what was written, for the /export reply. */
    suspend operator fun invoke(): String {
        val caseCount = cases()
        val clientCount = clients()
        dashboard()
        return "кейсов $caseCount, клиентов $clientCount, дашборд обновлён"
    }
}
