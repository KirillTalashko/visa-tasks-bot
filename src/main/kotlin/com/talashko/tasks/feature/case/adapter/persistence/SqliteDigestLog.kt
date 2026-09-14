package com.talashko.tasks.feature.case.adapter.persistence

import com.talashko.tasks.feature.case.port.DigestLog
import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.selectOne
import com.talashko.tasks.platform.db.update
import kotlinx.datetime.LocalDate
import kotlin.time.Instant

class SqliteDigestLog(private val db: Database) : DigestLog {

    override suspend fun wasSentOn(date: LocalDate): Boolean = db.read { conn ->
        conn.selectOne("SELECT 1 FROM digest_log WHERE sent_on = ?", date.toString()) { true } ?: false
    }

    override suspend fun recordSent(date: LocalDate, at: Instant, actionCount: Int): Boolean =
        db.transaction { conn ->
            // ON CONFLICT DO NOTHING turns "check, then write" into one atomic
            // step. Doing it as a SELECT followed by an INSERT would leave a
            // window where two passes both see "not sent yet".
            conn.update(
                """
                INSERT INTO digest_log(sent_on, sent_at, action_count) VALUES (?, ?, ?)
                ON CONFLICT(sent_on) DO NOTHING
                """.trimIndent(),
                // LocalDate.toString() is ISO-8601 'YYYY-MM-DD', which is what
                // the CHECK (sent_on = date(sent_on)) constraint expects.
                date.toString(), at, actionCount,
            ) > 0
        }
}
