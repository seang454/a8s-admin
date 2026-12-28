package co.istad.notification.service.port.output;

import co.istad.notification.service.dto.TelegramChat;

import java.util.Optional;

/** The one bot of A8S. Calls throw AlertDeliveryException when Telegram refuses or cannot be reached. */
public interface TelegramPort {

    boolean isEnabled();

    String botUsername();

    /** False when the bot reports its messages to another program (a webhook), which A8S must not disturb. */
    boolean canReadMessages();

    void sendHtml(String chatId, String html);

    /** The chat that sent exactly this start code. Never tells about any other chat: customers share the bot. */
    Optional<TelegramChat> findChatByStartCode(String code);
}
