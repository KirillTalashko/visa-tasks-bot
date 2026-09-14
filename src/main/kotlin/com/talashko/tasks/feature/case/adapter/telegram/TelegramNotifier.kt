package com.talashko.tasks.feature.case.adapter.telegram

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.ReplyMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.talashko.tasks.feature.case.port.Notifier
import com.talashko.tasks.shared.OutgoingMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val log = KotlinLogging.logger {}

/**
 * Delivers reminders to the owner over Telegram.
 *
 * The bot is passed as a supplier, not a value, because it is constructed after
 * this notifier during wiring (the bot needs the router, the router needs the
 * feature, the feature needs this notifier). The supplier is only ever called
 * when a job fires - long after startup - so the bot is always ready by then.
 */
class TelegramNotifier(
    private val ownerChatId: Long?,
    private val bot: () -> Bot,
) : Notifier {

    override suspend fun notifyOwner(message: OutgoingMessage): Boolean {
        val owner = ownerChatId ?: run {
            log.warn { "OWNER_CHAT_ID is not set; reminder not delivered" }
            return false
        }
        // sendMessage is a blocking HTTP call under the hood - keep it off the
        // polling thread.
        val delivered = withContext(Dispatchers.IO) {
            bot().sendMessage(ChatId.fromId(owner), message.text, replyMarkup = toMarkup(message)).isSuccess
        }
        if (!delivered) log.error { "failed to deliver reminder to $owner" }
        return delivered
    }

    private companion object {
        fun toMarkup(message: OutgoingMessage): ReplyMarkup? =
            if (message.keyboard.isEmpty()) {
                null
            } else {
                InlineKeyboardMarkup.create(
                    message.keyboard.map { row ->
                        row.map { InlineKeyboardButton.CallbackData(it.label, it.callbackData) }
                    },
                )
            }
    }
}
