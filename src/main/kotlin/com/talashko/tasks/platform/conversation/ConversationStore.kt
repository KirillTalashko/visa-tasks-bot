package com.talashko.tasks.platform.conversation

import kotlin.time.Instant

/**
 * Persistence for in-progress dialogs. Declared here in the platform, backed by
 * SQLite in the adapter. The state is saved after EVERY step so a restart in
 * the middle of a ten-question intake loses nothing.
 */
interface ConversationStore {

    suspend fun find(key: ConversationKey): ConversationState?

    /** Insert or replace the state for its key. */
    suspend fun save(state: ConversationState)

    suspend fun delete(key: ConversationKey)

    /**
     * Which subject a plain (non-command) message in this chat is about.
     *
     * Null - the common case for text-only intake - means "the dialog with no
     * subject". The last button press sets this so a typed answer lands on the
     * right case once the checkpoint loop exists.
     */
    suspend fun activeSubject(chatId: Long): String?

    suspend fun setActiveSubject(chatId: Long, subjectId: String, at: Instant)

    suspend fun clearActiveSubject(chatId: Long)

    /**
     * Deletes abandoned dialog state and stale active-subject pointers. Returns
     * how many conversation rows were removed. Driven by the cleanup job once
     * the scheduler exists; a forgotten dialog must not block the chat forever.
     */
    suspend fun deleteStale(stateOlderThan: Instant, subjectOlderThan: Instant): Int
}
