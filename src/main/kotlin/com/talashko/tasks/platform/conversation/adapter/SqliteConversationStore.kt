package com.talashko.tasks.platform.conversation.adapter

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.ConversationState
import com.talashko.tasks.platform.conversation.ConversationStore
import com.talashko.tasks.platform.conversation.Answers
import com.talashko.tasks.platform.db.Database
import com.talashko.tasks.platform.db.getInstant
import com.talashko.tasks.platform.db.select
import com.talashko.tasks.platform.db.selectOne
import com.talashko.tasks.platform.db.update
import kotlin.time.Instant

/** SQLite implementation over the V2 conversation_state and active_subject tables. */
class SqliteConversationStore(private val db: Database) : ConversationStore {

    override suspend fun find(key: ConversationKey): ConversationState? = db.read { conn ->
        conn.selectOne(
            """
            SELECT flow_id, step_index, answers, started_at, updated_at
            FROM conversation_state WHERE chat_id = ? AND subject_id = ?
            """.trimIndent(),
            key.chatId, key.subjectId,
        ) { rs ->
            ConversationState(
                key = key,
                flowId = rs.getString("flow_id"),
                stepIndex = rs.getInt("step_index"),
                answers = decode(rs.getString("answers")),
                startedAt = rs.getInstant("started_at"),
                updatedAt = rs.getInstant("updated_at"),
            )
        }
    }

    override suspend fun save(state: ConversationState) = db.transaction { conn ->
        conn.update(
            """
            INSERT INTO conversation_state(chat_id, subject_id, flow_id, step_index, answers, started_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(chat_id, subject_id) DO UPDATE SET
                flow_id    = excluded.flow_id,
                step_index = excluded.step_index,
                answers    = excluded.answers,
                updated_at = excluded.updated_at
            """.trimIndent(),
            state.key.chatId,
            state.key.subjectId,
            state.flowId,
            state.stepIndex.toLong(),
            encode(state.answers),
            state.startedAt,
            state.updatedAt,
        )
        Unit
    }

    override suspend fun delete(key: ConversationKey) = db.transaction { conn ->
        conn.update(
            "DELETE FROM conversation_state WHERE chat_id = ? AND subject_id = ?",
            key.chatId, key.subjectId,
        )
        Unit
    }

    override suspend fun activeSubject(chatId: Long): String? = db.read { conn ->
        conn.selectOne("SELECT subject_id FROM active_subject WHERE chat_id = ?", chatId) {
            it.getString("subject_id")
        }
    }

    override suspend fun setActiveSubject(chatId: Long, subjectId: String, at: Instant) = db.transaction { conn ->
        conn.update(
            """
            INSERT INTO active_subject(chat_id, subject_id, set_at) VALUES (?, ?, ?)
            ON CONFLICT(chat_id) DO UPDATE SET subject_id = excluded.subject_id, set_at = excluded.set_at
            """.trimIndent(),
            chatId, subjectId, at,
        )
        Unit
    }

    override suspend fun clearActiveSubject(chatId: Long) = db.transaction { conn ->
        conn.update("DELETE FROM active_subject WHERE chat_id = ?", chatId)
        Unit
    }

    override suspend fun deleteStale(stateOlderThan: Instant, subjectOlderThan: Instant): Int =
        db.transaction { conn ->
            val removed = conn.update("DELETE FROM conversation_state WHERE updated_at < ?", stateOlderThan)
            conn.update("DELETE FROM active_subject WHERE set_at < ?", subjectOlderThan)
            removed
        }

    private companion object {
        // gson is thread-safe once built; one instance is enough.
        val GSON: Gson = Gson()
        val MAP_TYPE = object : TypeToken<Map<String, String>>() {}.type

        fun encode(answers: Answers): String = GSON.toJson(answers)

        fun decode(json: String): Answers = GSON.fromJson(json, MAP_TYPE) ?: emptyMap()
    }
}
