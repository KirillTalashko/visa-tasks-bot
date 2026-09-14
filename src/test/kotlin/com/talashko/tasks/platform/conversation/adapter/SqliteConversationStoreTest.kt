package com.talashko.tasks.platform.conversation.adapter

import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.TestDatabase
import com.talashko.tasks.platform.conversation.ConversationKey
import com.talashko.tasks.platform.conversation.ConversationState
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours

class SqliteConversationStoreTest {

    private val fixture = TestDatabase()
    private val store = SqliteConversationStore(fixture.database)

    @AfterTest
    fun tearDown() = fixture.close()

    private fun state(
        chatId: Long = 42,
        subject: String = "",
        step: Int = 1,
        answers: Map<String, String> = mapOf("a" to "1"),
    ) = ConversationState(ConversationKey(chatId, subject), "intake", step, answers, TEST_NOW, TEST_NOW)

    @Test
    fun `saves and reads back a state`() = runBlocking {
        val original = state(answers = mapOf("client_name" to "Кирилл", "country" to "США"))
        store.save(original)

        assertEquals(original, store.find(original.key))
    }

    @Test
    fun `save replaces an existing state for the same key`() = runBlocking {
        store.save(state(step = 1))
        store.save(state(step = 5, answers = mapOf("a" to "1", "b" to "2")))

        val loaded = store.find(ConversationKey(42))!!
        assertEquals(5, loaded.stepIndex)
        assertEquals(mapOf("a" to "1", "b" to "2"), loaded.answers)
    }

    @Test
    fun `answers survive characters that would break naive JSON`() = runBlocking {
        // Quotes, backslashes and newlines in user input are exactly what a
        // hand-rolled encoder gets wrong; gson must round-trip them intact.
        val nasty = mapOf(
            "quote" to "Иванов \"Ваня\"",
            "backslash" to "C:\\docs\\виза",
            "newline" to "строка1\nстрока2",
            "comma" to "справка, паспорт",
            "emoji" to "виза ✅",
        )
        store.save(state(answers = nasty))
        assertEquals(nasty, store.find(ConversationKey(42))!!.answers)
    }

    @Test
    fun `delete removes the state`() = runBlocking {
        store.save(state())
        store.delete(ConversationKey(42))
        assertNull(store.find(ConversationKey(42)))
    }

    @Test
    fun `states with the same chat but different subjects are independent`() = runBlocking {
        store.save(state(subject = "", answers = mapOf("x" to "intake")))
        store.save(state(subject = "act:7", answers = mapOf("x" to "checkpoint")))

        assertEquals("intake", store.find(ConversationKey(42, ""))!!.answers["x"])
        assertEquals("checkpoint", store.find(ConversationKey(42, "act:7"))!!.answers["x"])
    }

    @Test
    fun `active subject is set, read and replaced`() = runBlocking {
        assertNull(store.activeSubject(42))

        store.setActiveSubject(42, "act:7", TEST_NOW)
        assertEquals("act:7", store.activeSubject(42))

        store.setActiveSubject(42, "act:9", TEST_NOW + 1.hours)
        assertEquals("act:9", store.activeSubject(42), "one row per chat; the newer subject wins")

        store.clearActiveSubject(42)
        assertNull(store.activeSubject(42))
    }

    @Test
    fun `deleteStale removes only rows past their cutoff`() = runBlocking {
        // started_at must not exceed updated_at (schema CHECK), so move both.
        store.save(state(chatId = 1).copy(startedAt = TEST_NOW - 30.hours, updatedAt = TEST_NOW - 30.hours))
        store.save(state(chatId = 2).copy(startedAt = TEST_NOW - 1.hours, updatedAt = TEST_NOW - 1.hours))
        store.setActiveSubject(3, "act:1", TEST_NOW - 30.hours)
        store.setActiveSubject(4, "act:2", TEST_NOW - 1.hours)

        val removed = store.deleteStale(stateOlderThan = TEST_NOW - 24.hours, subjectOlderThan = TEST_NOW - 24.hours)

        assertEquals(1, removed)
        assertNull(store.find(ConversationKey(1)))
        assertEquals(2L, store.find(ConversationKey(2))!!.key.chatId)
        assertNull(store.activeSubject(3))
        assertEquals("act:2", store.activeSubject(4))
    }
}
