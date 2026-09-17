package com.talashko.tasks.platform.conversation

import com.talashko.tasks.FakeConversationStore
import com.talashko.tasks.MutableClock
import com.talashko.tasks.TEST_NOW
import com.talashko.tasks.platform.Command
import com.talashko.tasks.platform.FeatureModule
import com.talashko.tasks.shared.OutgoingMessage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConversationRouterTest {

    private val store = FakeConversationStore()
    private val clock = MutableClock(TEST_NOW)
    private val completed = mutableListOf<Answers>()

    private val chat = 42L

    /** A two-question flow: name, then a да/нет confirmation. */
    private fun greetFlow() = ConversationFlow(
        id = "greet",
        trigger = ConversationFlow.Trigger.ByCommand("hi"),
        help = "поздороваться",
        steps = listOf(
            Step(
                key = "name",
                prompt = { "Как тебя зовут?" },
                validate = { if (it.isBlank()) Validation.Reject("Пусто. Как тебя зовут?") else Validation.Accept(it.trim()) },
            ),
            Step(
                key = "confirm",
                prompt = { "Сохранить, ${it["name"]}? (да/нет)" },
                validate = {
                    when (it.trim().lowercase()) {
                        "да" -> Validation.Accept("yes")
                        "нет" -> Validation.Cancel("Отменено.")
                        else -> Validation.Reject("да или нет?")
                    }
                },
            ),
        ),
        onComplete = { _, answers -> completed += answers; OutgoingMessage("Готово, ${answers["name"]}.") },
    )

    private fun module(vararg commands: Command) = object : FeatureModule {
        override val flows = listOf(greetFlow())
        override val commands = commands.toList()
    }

    private fun router(vararg commands: Command) =
        ConversationRouter(listOf(module(*commands)), store, clock)

    @Test
    fun `a command starts its flow and asks the first question`() = runBlocking {
        val reply = router().onCommand(chat, "hi", emptyList())
        assertEquals("Как тебя зовут?", reply.text)
        assertTrue(store.find(ConversationKey(chat)) != null, "state must be persisted after the first prompt")
    }

    @Test
    fun `answers advance through the flow to completion`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())

        val second = r.onText(chat, "Иван")
        assertEquals("Сохранить, Иван? (да/нет)", second.text)

        val done = r.onText(chat, "да")
        assertEquals("Готово, Иван.", done.text)
        assertEquals(listOf(mapOf("name" to "Иван", "confirm" to "yes")), completed)
        assertTrue(store.isEmpty(), "state must be cleared once the flow completes")
    }

    @Test
    fun `a rejected answer stays on the same step and saves nothing`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())

        val reply = r.onText(chat, "   ")
        assertEquals("Пусто. Как тебя зовут?", reply.text)

        val state = store.find(ConversationKey(chat))!!
        assertEquals(0, state.stepIndex, "must not advance on a rejected answer")
        assertTrue(state.answers.isEmpty())
    }

    @Test
    fun `a reject mid-flow keeps the earlier answers and then completes`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())
        r.onText(chat, "Иван") // step 0 accepted -> now on the confirm step

        // Rejecting on step 1 must NOT lose the name captured on step 0.
        val rejected = r.onText(chat, "может быть")
        assertEquals("да или нет?", rejected.text)
        val state = store.find(ConversationKey(chat))!!
        assertEquals(1, state.stepIndex, "must stay on the confirm step")
        assertEquals("Иван", state.answers["name"], "the earlier answer must survive the reject")

        // A valid answer now completes with the earlier answer intact.
        r.onText(chat, "да")
        assertEquals(listOf(mapOf("name" to "Иван", "confirm" to "yes")), completed)
    }

    @Test
    fun `a back answer re-renders the previous step and then flows forward`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())
        r.onText(chat, "Иван") // step 0 accepted -> on the confirm step

        val back = r.onText(chat, BACK)
        assertEquals("Как тебя зовут?", back.text, "back returns to the name step")

        // Re-answering advances normally, with the new value.
        val confirm = r.onText(chat, "Пётр")
        assertEquals("Сохранить, Пётр? (да/нет)", confirm.text)
    }

    @Test
    fun `a back at the first step just re-renders it`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())

        val reply = r.onText(chat, BACK)
        assertEquals("Как тебя зовут?", reply.text, "nothing before step 0; stay put")
    }

    @Test
    fun `a cancel from a confirmation step aborts without calling onComplete`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())
        r.onText(chat, "Иван")

        val reply = r.onText(chat, "нет")
        assertEquals("Отменено.", reply.text)
        assertTrue(completed.isEmpty(), "onComplete must not run when the flow is cancelled")
        assertTrue(store.isEmpty())
    }

    @Test
    fun `slash cancel aborts an in-progress flow`() = runBlocking {
        val r = router()
        r.onCommand(chat, "hi", emptyList())

        assertEquals("Отменено.", r.onCommand(chat, "cancel", emptyList()).text)
        assertTrue(store.isEmpty())
        assertEquals("Нечего отменять.", r.onCommand(chat, "cancel", emptyList()).text)
    }

    @Test
    fun `plain commands run their handler`() = runBlocking {
        val r = router(Command("ping", "проверка") { OutgoingMessage("pong to ${it.chatId}") })
        assertEquals("pong to 42", r.onCommand(chat, "ping", emptyList()).text)
    }

    @Test
    fun `an unknown command is reported`() = runBlocking {
        assertContains(router().onCommand(chat, "wat", emptyList()).text, "Не знаю такой команды")
    }

    @Test
    fun `start greets with the chat id`() = runBlocking {
        val reply = router().onCommand(chat, "start", emptyList()).text
        assertContains(reply, "42")
        assertContains(reply, "/help")
    }

    @Test
    fun `start warns when the owner is not configured`() = runBlocking {
        val mod: FeatureModule = module()
        val router = ConversationRouter(listOf(mod), store, clock, ownerConfigured = false)
        val reply = router.onCommand(chat, "start", emptyList()).text
        assertContains(reply, "42") // still shows the chat id so it can be set
        assertContains(reply, "OWNER_CHAT_ID") // warns reminders will not be delivered
    }

    @Test
    fun `help lists flows and plain commands`() = runBlocking {
        val reply = router(Command("list", "активные кейсы") { OutgoingMessage("") }).onCommand(chat, "help", emptyList()).text
        assertContains(reply, "/hi — поздороваться")
        assertContains(reply, "/list — активные кейсы")
        assertContains(reply, "/cancel")
    }

    @Test
    fun `plain text with no active flow gives a hint`() = runBlocking {
        val reply = router().onText(chat, "просто текст").text
        assertContains(reply, "/help")
    }

    @Test
    fun `an orphaned state referencing a removed flow is dropped`() = runBlocking {
        // Simulate a jar that no longer contains the flow the state points to.
        store.save(
            ConversationState(ConversationKey(chat), "removed-flow", 0, emptyMap(), TEST_NOW, TEST_NOW),
        )
        val reply = router().onText(chat, "hello").text
        assertContains(reply, "устарел")
        assertTrue(store.isEmpty(), "the orphaned state must be cleared")
    }

    @Test
    fun `a saved step index beyond a reshaped flow is dropped, not crashed`() = runBlocking {
        // A deploy shrinks the flow (same id) while a dialog sits at an index the
        // new flow no longer has. It must be dropped like an orphan, not throw
        // IndexOutOfBounds and wedge the chat until /cancel.
        store.save(
            ConversationState(ConversationKey(chat), "greet", stepIndex = 9, emptyMap(), TEST_NOW, TEST_NOW),
        )
        val reply = router().onText(chat, "что-нибудь").text
        assertContains(reply, "устарел")
        assertTrue(store.isEmpty(), "the stale state must be cleared")
    }

    @Test
    fun `a step is skipped when its condition holds`() = runBlocking {
        val flow = ConversationFlow(
            id = "branch",
            trigger = ConversationFlow.Trigger.ByCommand("b"),
            steps = listOf(
                Step("a", { "A?" }),
                Step("skipme", { "should not be asked" }, skipIf = { it["a"] == "skip" }),
                Step("c", { "C?" }),
            ),
            onComplete = { _, answers -> completed += answers; OutgoingMessage("done") },
        )
        val r = ConversationRouter(
            listOf(object : FeatureModule { override val flows = listOf(flow) }),
            store, clock,
        )
        r.onCommand(chat, "b", emptyList())
        assertEquals("C?", r.onText(chat, "skip").text, "the middle step must be skipped")
        assertEquals("done", r.onText(chat, "cval").text)
        assertEquals(mapOf("a" to "skip", "c" to "cval"), completed.single())
    }

    // --- button presses ---------------------------------------------------

    /** A ByCallback flow: pressing "do:7" runs onStart (recording it) then asks one question. */
    private fun callbackModule() = object : FeatureModule {
        override val flows = listOf(
            ConversationFlow(
                id = "cb",
                trigger = ConversationFlow.Trigger.ByCallback("do"),
                onStart = { param ->
                    if (param == "bad") StartResult.Abort("Нельзя.")
                    else StartResult.Proceed(subjectId = "item:$param", seed = mapOf("p" to param))
                },
                steps = listOf(
                    Step(
                        key = "note",
                        prompt = { "Заметка для ${it["p"]}?" },
                        keyboard = { listOf(listOf(AnswerButton("Пропустить", "-"))) },
                    ),
                ),
                onComplete = { key, answers -> completed += (answers + ("subject" to key.subjectId)); OutgoingMessage("готово ${key.subjectId}") },
            ),
        )
        override val callbacks = listOf(
            com.talashko.tasks.platform.CallbackHandler("ping") { ctx ->
                com.talashko.tasks.shared.OutgoingMessage("pong ${ctx.params.joinToString(",")}")
            },
        )
    }

    @Test
    fun `a button press starts its ByCallback flow under the right subject`() = runBlocking {
        val r = ConversationRouter(listOf(callbackModule()), store, clock)

        val reply = r.onCallback(chat, "do:7")
        assertEquals("Заметка для 7?", reply.text)
        // The step's button carries the subject so the answer routes back precisely.
        assertEquals("flow:item:7=-", reply.keyboard.single().single().callbackData)
        assertTrue(store.find(ConversationKey(chat, "item:7")) != null)
    }

    @Test
    fun `a flow answer button routes to its own dialog and completes`() = runBlocking {
        val r = ConversationRouter(listOf(callbackModule()), store, clock)
        r.onCallback(chat, "do:7")

        val done = r.onCallback(chat, "flow:item:7=skip-note")
        assertEquals("готово item:7", done.text)
        assertEquals(mapOf("p" to "7", "note" to "skip-note", "subject" to "item:7"), completed.single())
    }

    @Test
    fun `onStart can abort a stale button without starting a dialog`() = runBlocking {
        val r = ConversationRouter(listOf(callbackModule()), store, clock)
        assertEquals("Нельзя.", r.onCallback(chat, "do:bad").text)
        assertTrue(store.isEmpty())
    }

    @Test
    fun `a one-shot callback handler runs on its prefix`() = runBlocking {
        val r = ConversationRouter(listOf(callbackModule()), store, clock)
        assertEquals("pong 1,2", r.onCallback(chat, "ping:1:2").text)
    }

    @Test
    fun `an unknown button and a stale flow answer are reported, not crashed`() = runBlocking {
        val r = ConversationRouter(listOf(callbackModule()), store, clock)
        assertContains(r.onCallback(chat, "nope:1").text, "Неизвестная кнопка")
        assertContains(r.onCallback(chat, "flow:item:99=x").text, "уже завершён")
    }
}
