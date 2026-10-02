package com.talashko.tasks.feature.case.adapter.persistence

import com.talashko.tasks.feature.case.model.Client
import com.talashko.tasks.feature.case.model.ClientDraft
import com.talashko.tasks.feature.case.model.ClientId
import com.talashko.tasks.feature.case.port.ClientRepository
import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.getInstant
import com.talashko.tasks.platform.db.insertReturningId
import com.talashko.tasks.platform.db.select
import com.talashko.tasks.platform.db.selectOne
import com.talashko.tasks.platform.db.toStoredPrecision
import com.talashko.tasks.platform.db.update
import java.sql.ResultSet
import kotlin.time.Clock

/**
 * SQLite implementation of [ClientRepository]. Mirrors [SqliteCaseRepository]:
 * hand-written row mapping, a Kotlin-folded `full_name_lc` for Cyrillic search,
 * and [clock] only for created_at/updated_at.
 */
class SqliteClientRepository(
    private val db: Database,
    private val clock: Clock,
) : ClientRepository {

    override suspend fun create(draft: ClientDraft): Client {
        val fullName = draft.fullName.trim()
        require(fullName.isNotEmpty()) { "client full name must not be blank" }

        return db.transaction { conn ->
            val now = clock.now().toStoredPrecision()
            // code is filled in a second step: it derives from the id, which
            // only exists after the insert.
            val id = conn.insertReturningId(
                """
                INSERT INTO clients(
                    code, full_name, full_name_lc, telegram, phone, email,
                    citizenship, residence, birth_date, first_contact_date, last_contact_date,
                    source, referred_by, family_id, comment, created_at, updated_at)
                VALUES ('', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                fullName,
                fullName.lowercase(),
                draft.telegram,
                draft.phone,
                draft.email,
                draft.citizenship,
                draft.residence,
                draft.birthDate,
                draft.firstContactDate,
                draft.lastContactDate,
                draft.source,
                draft.referredBy,
                draft.familyId,
                draft.comment,
                now,
                now,
            )
            val code = codeFor(id)
            conn.update("UPDATE clients SET code = ? WHERE id = ?", code, id)

            Client(
                id = ClientId(id),
                code = code,
                fullName = fullName,
                telegram = draft.telegram,
                phone = draft.phone,
                email = draft.email,
                citizenship = draft.citizenship,
                residence = draft.residence,
                birthDate = draft.birthDate,
                firstContactDate = draft.firstContactDate,
                lastContactDate = draft.lastContactDate,
                source = draft.source,
                referredBy = draft.referredBy,
                familyId = draft.familyId,
                comment = draft.comment,
                createdAt = now,
                updatedAt = now,
            )
        }
    }

    override suspend fun findById(id: ClientId): Client? = db.read { conn ->
        conn.selectOne("SELECT $CLIENT_COLUMNS FROM clients WHERE id = ?", id.value) { it.toClient() }
    }

    override suspend fun findByCode(code: String): Client? {
        // Tolerate "CL0001" / "cl-0001" / "CL 0001" for the stored "CL-0001": both
        // sides are upper-cased and stripped of the hyphen/spaces before comparing.
        val normalized = code.trim().uppercase().replace("-", "").replace(" ", "")
        if (normalized.isEmpty()) return null
        return db.read { conn ->
            conn.selectOne(
                "SELECT $CLIENT_COLUMNS FROM clients WHERE code <> '' AND UPPER(REPLACE(code, '-', '')) = ?",
                normalized,
            ) { it.toClient() }
        }
    }

    override suspend fun search(query: String): List<Client> {
        val needle = escapeLike(query.trim().lowercase())
        if (needle.isEmpty()) return emptyList()
        return db.read { conn ->
            conn.select(
                """
                SELECT $CLIENT_COLUMNS FROM clients
                WHERE full_name_lc LIKE '%' || ? || '%' ESCAPE '\'
                ORDER BY full_name
                """.trimIndent(),
                needle,
            ) { it.toClient() }
        }
    }

    override suspend fun listAll(): List<Client> = db.read { conn ->
        conn.select("SELECT $CLIENT_COLUMNS FROM clients ORDER BY created_at, id") { it.toClient() }
    }

    override suspend fun nextFamilyCode(): String = db.read { conn ->
        // Read the existing FAM-* codes, take the highest number, add one. A tiny
        // table, so a scan is cheaper than keeping a counter in sync.
        val highest = conn.select(
            "SELECT family_id FROM clients WHERE family_id LIKE 'FAM-%'",
        ) { it.getString("family_id") }
            .mapNotNull { FAM_NUMBER.find(it)?.value?.toIntOrNull() }
            .maxOrNull() ?: 0
        "FAM-%04d".format(highest + 1)
    }

    override suspend fun setLastContactDate(id: ClientId, date: String): Boolean = db.transaction { conn ->
        conn.update(
            "UPDATE clients SET last_contact_date = ?, updated_at = ? WHERE id = ?",
            date, clock.now().toStoredPrecision(), id.value,
        ) > 0
    }

    override suspend fun setField(id: ClientId, field: String, value: String): Boolean = db.transaction { conn ->
        val now = clock.now().toStoredPrecision()
        when {
            field == "full_name" -> {
                val name = value.trim()
                if (name.isEmpty()) return@transaction false // name is required - cannot be cleared
                // full_name_lc must move with it, or Cyrillic search would go stale.
                conn.update(
                    "UPDATE clients SET full_name = ?, full_name_lc = ?, updated_at = ? WHERE id = ?",
                    name, name.lowercase(), now, id.value,
                ) > 0
            }
            // The whitelist is the injection guard: only these column names reach the SQL.
            field in EDITABLE_FIELDS ->
                conn.update("UPDATE clients SET $field = ?, updated_at = ? WHERE id = ?", value, now, id.value) > 0
            else -> false
        }
    }

    private companion object {
        const val CLIENT_COLUMNS =
            "id, code, full_name, telegram, phone, email, citizenship, residence, " +
                "birth_date, first_contact_date, last_contact_date, source, referred_by, family_id, " +
                "comment, created_at, updated_at"

        fun codeFor(id: Long): String = "CL-%04d".format(id)

        /** Columns the edit menu may change (full_name is handled separately; id/code/dates are not). */
        val EDITABLE_FIELDS = setOf(
            "telegram", "phone", "email", "citizenship", "residence", "birth_date",
            "first_contact_date", "last_contact_date", "source", "referred_by", "family_id", "comment",
        )

        /** The digits of a "FAM-0007" code. */
        val FAM_NUMBER = Regex("""\d+""")

        fun ResultSet.toClient() = Client(
            id = ClientId(getLong("id")),
            code = getString("code"),
            fullName = getString("full_name"),
            telegram = getString("telegram"),
            phone = getString("phone"),
            email = getString("email"),
            citizenship = getString("citizenship"),
            residence = getString("residence"),
            birthDate = getString("birth_date"),
            firstContactDate = getString("first_contact_date"),
            lastContactDate = getString("last_contact_date"),
            source = getString("source"),
            referredBy = getString("referred_by"),
            familyId = getString("family_id"),
            comment = getString("comment"),
            createdAt = getInstant("created_at"),
            updatedAt = getInstant("updated_at"),
        )

        /** Same LIKE escaping as [SqliteCaseRepository]. */
        fun escapeLike(input: String): String = input
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
    }
}
