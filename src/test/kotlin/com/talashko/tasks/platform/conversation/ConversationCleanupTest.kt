package com.talashko.tasks.platform.conversation

import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.platform.conversation.adapter.SqliteConversationStore
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours

class ConversationCleanupTest {

    private val fixture = TestDatabase()
    private val clock = MutableClock(TEST_NOW)
    private val store = SqliteConversationStore(fixture.database)
    private val cleanup = ConversationCleanup(store, clock, ttl = 24.hours)

    @AfterTest
    fun tearDown() = fixture.close()

    @Test
    fun `sweep drops dialogs abandoned longer than the ttl and keeps fresh ones`(): Unit = runBlocking {
        val old = TEST_NOW - 30.hours
        val fresh = TEST_NOW - 1.hours
        store.save(ConversationState(ConversationKey(1), "intake", 0, emptyMap(), old, old))
        store.save(ConversationState(ConversationKey(2), "intake", 0, emptyMap(), fresh, fresh))

        cleanup.sweep()

        assertNull(store.find(ConversationKey(1)), "a 30h-old dialog must be swept")
        assertNotNull(store.find(ConversationKey(2)), "a 1h-old dialog must survive")
    }

    @Test
    fun `a dialog answered recently keeps its typing pointer, however long ago it started`(): Unit = runBlocking {
        // The pointer used to expire on the dialog's START time while the dialog
        // itself expired on its LAST STEP, so a checkpoint opened yesterday and
        // answered an hour ago survived with no routing: every typed answer to its
        // live prompt came back "Не понимаю". Both must now age on the same clock.
        val started = TEST_NOW - 30.hours
        val lastStep = TEST_NOW - 1.hours
        val key = ConversationKey(1, "act:7")
        store.save(ConversationState(key, "checkpoint", 1, emptyMap(), started, lastStep))
        store.setActiveSubject(key.chatId, key.subjectId, lastStep) // refreshed by the last answer

        cleanup.sweep()

        assertNotNull(store.find(key), "the dialog itself survives - it was answered an hour ago")
        assertEquals("act:7", store.activeSubject(key.chatId), "so must the pointer that routes typing to it")
    }
}
