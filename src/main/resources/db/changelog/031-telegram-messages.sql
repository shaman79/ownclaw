--liquibase formatted sql

--changeset ownclaw:031-telegram-messages
-- Which row of a chat each message in Telegram shows, so a reply to it can be read with what it
-- replies to (TelegramBotService#repliedTo): the bot's answers and delivered results, every part of a long
-- one, and the user's own messages. A row deleted with its chat takes these with it; a message with
-- no row here -- a command's reply, or one from before this release -- is not known.
CREATE TABLE telegram_messages (
    chat_id         INTEGER NOT NULL,
    message_id      INTEGER NOT NULL,
    conversation_id TEXT    NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    PRIMARY KEY (chat_id, message_id)
);
CREATE INDEX idx_telegram_messages_conversation ON telegram_messages(conversation_id);
