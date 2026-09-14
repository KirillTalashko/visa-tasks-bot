package com.talashko.tasks.platform.telegram

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.bot
import com.github.kotlintelegrambot.dispatch
import com.github.kotlintelegrambot.dispatcher.callbackQuery
import com.github.kotlintelegrambot.dispatcher.message
import com.github.kotlintelegrambot.dispatcher.telegramError
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.ReplyMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.github.kotlintelegrambot.extensions.filters.Filter
import com.github.kotlintelegrambot.logging.LogLevel
import com.talashko.tasks.platform.conversation.ConversationRouter
import com.talashko.tasks.shared.OutgoingMessage
import io.github.oshai.kotlinlogging.KotlinLogging

private val log = KotlinLogging.logger {}

/**
 * The whole Telegram surface: hand every message or button press to the router,
 * send back what it returns. All decisions live in [ConversationRouter], which
 * is Telegram-free and unit-tested; this file is the thin glue the architecture
 * keeps at the edge.
 *
 * Two handlers: one message(Filter.All) for text (commands and answers alike,
 * told apart by the leading slash) and one callbackQuery("") that catches every
 * button press (empty filter -> data.contains("") -> matches all). Exactly one
 * handler fires per update, so there is no handler-precedence to reason about.
 */
class TelegramGateway(
    private val token: String,
    private val ownerChatId: Long?,
    private val router: ConversationRouter,
) {
    /**
     * The one Bot instance - it both polls and sends. Built eagerly (the router
     * is ready by construction time) and exposed so the notifier can send
     * through the same instance. Polling does not start until [start].
     */
    val bot: Bot = build()

    fun start() {
        log.info { "Starting long polling" }
        bot.startPolling()
    }

    private fun build(): Bot = bot {
        token = this@TelegramGateway.token
        logLevel = LogLevel.Error

        dispatch {
            message(Filter.All) {
                val chatId = message.chat.id
                if (!isOwner(chatId)) return@message
                val text = message.text ?: return@message // ignore non-text (photos, stickers)

                val reply = route(chatId) {
                    if (text.startsWith("/")) {
                        val (name, args) = parseCommand(text)
                        router.onCommand(chatId, name, args)
                    } else {
                        router.onText(chatId, text)
                    }
                }
                bot.send(chatId, reply)
            }

            callbackQuery("") {
                // Answer EVERY press, always, or the button spins on the client
                // until it times out and looks like a hung bot (feature-case.md
                // section 5). Do it centrally here, not in each handler.
                bot.answerCallbackQuery(callbackQuery.id)

                val chatId = callbackQuery.message?.chat?.id ?: return@callbackQuery
                if (!isOwner(chatId)) return@callbackQuery
                val data = callbackQuery.data

                val reply = route(chatId) { router.onCallback(chatId, data) }
                bot.send(chatId, reply)
            }

            // Without this the library retries getUpdates silently on a bad token
            // or a network blip, and the bot looks dead with no clue why.
            telegramError {
                log.error { "Polling error: ${error.getErrorMessage()}" }
            }
        }
    }

    /** Private bot: once OWNER_CHAT_ID is set, ignore everyone else. */
    private fun isOwner(chatId: Long): Boolean {
        val ok = ownerChatId == null || chatId == ownerChatId
        if (!ok) log.warn { "ignoring update from foreign chat $chatId" }
        return ok
    }

    /** The router guards its own handlers; this is the last net so one bad update never kills polling. */
    private inline fun route(chatId: Long, block: () -> OutgoingMessage): OutgoingMessage =
        try {
            block()
        } catch (e: Exception) {
            log.error(e) { "routing failed for chat $chatId" }
            OutgoingMessage("Что-то пошло не так. Записал ошибку в лог.")
        }

    private fun Bot.send(chatId: Long, msg: OutgoingMessage) {
        if (msg.text.isBlank() && msg.keyboard.isEmpty()) return
        val result = sendMessage(chatId = ChatId.fromId(chatId), text = msg.text, replyMarkup = toMarkup(msg))
        // A failed reply (too long, rate limit, network) is otherwise invisible;
        // at least leave a trace. Nothing to retry - the user can act again.
        if (!result.isSuccess) log.error { "failed to send a reply to chat $chatId" }
    }

    private companion object {
        fun toMarkup(msg: OutgoingMessage): ReplyMarkup? =
            if (msg.keyboard.isEmpty()) {
                null
            } else {
                InlineKeyboardMarkup.create(
                    msg.keyboard.map { row -> row.map { InlineKeyboardButton.CallbackData(it.label, it.callbackData) } },
                )
            }

        /** "/done@bot  42" -> ("done", ["42"]); strips a @botname suffix. */
        fun parseCommand(text: String): Pair<String, List<String>> {
            val parts = text.trim().split(Regex("\\s+"))
            val name = parts.first().removePrefix("/").substringBefore("@").lowercase()
            return name to parts.drop(1)
        }
    }
}
