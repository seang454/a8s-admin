package co.istad.notification.service.dto;

/**
 * Opens the A8S bot with a private code, which proves whose chat answered.
 *
 * @param available false when Telegram is switched off on this server; the addresses are then null
 * @param findsChat false when another program receives the messages of this bot; the chat id must be typed then
 */
public record TelegramLink(boolean available, boolean findsChat, String chatUrl, String groupUrl) {
}
