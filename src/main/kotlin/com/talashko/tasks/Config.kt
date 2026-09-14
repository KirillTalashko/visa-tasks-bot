package com.talashko.tasks

import kotlinx.datetime.TimeZone

/**
 * All runtime configuration comes from environment variables — same contract
 * as the systemd unit on the VPS (see /opt/tasksbot/env in deploy-vps.md).
 */
data class Config(
    val botToken: String,
    val ownerChatId: Long?,
    val dbPath: String,
    val displayZone: TimeZone,
    /**
     * Google Sheets backup export. BOTH must be set for it to run; either unset
     * leaves the export off (the bot runs unchanged) so the sheet can be wired up
     * after the first deploy. The credentials FILE holds the service-account
     * private key - a secret, so it lives on disk (mode 600), never in code.
     */
    val sheetId: String?,
    val sheetsCredentialsFile: String?,
) {
    /** True only when both the sheet id and the credentials file are configured. */
    val sheetsEnabled: Boolean get() = sheetId != null && sheetsCredentialsFile != null

    companion object {
        fun fromEnv(): Config = Config(
            botToken = requireNotNull(System.getenv("BOT_TOKEN")) { "BOT_TOKEN is not set" },
            ownerChatId = System.getenv("OWNER_CHAT_ID")?.let {
                requireNotNull(it.toLongOrNull()) { "OWNER_CHAT_ID must be a number, got: '$it'" }
            },
            dbPath = System.getenv("DB_PATH") ?: "data/tasks.db",
            displayZone = TimeZone.of(System.getenv("TZ_DISPLAY") ?: "America/Sao_Paulo"),
            sheetId = System.getenv("GOOGLE_SHEET_ID")?.takeIf { it.isNotBlank() },
            sheetsCredentialsFile = System.getenv("GOOGLE_CREDENTIALS_FILE")?.takeIf { it.isNotBlank() },
        )
    }
}
