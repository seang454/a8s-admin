package co.istad.notification.infrastructure.channels.adapter;

import co.istad.notification.service.AlertDeliveryException;
import co.istad.notification.service.dto.TelegramChat;
import co.istad.notification.service.port.output.TelegramPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The A8S bot. Its token is part of every address, so an address is never logged. */
@Slf4j
@Component
public class TelegramBotAdapter implements TelegramPort {

    private static final Duration TIMEOUT = Duration.ofSeconds(8);

    private static final Duration CODE_LIFETIME = Duration.ofMinutes(30);
    private static final Duration READ_PAUSE = Duration.ofSeconds(2);
    /** "/start code" in a private chat, "/start@bot code" in a group. */
    private static final Pattern START = Pattern.compile("^/start(?:@\\w+)?\\s+([0-9a-f]{32})$");

    private record StartedChat(TelegramChat chat, Instant at) {
    }

    private final boolean enabled;
    private final String apiBaseUrl;
    private final String botToken;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ObjectMapper json = new ObjectMapper();

    private final Map<String, StartedChat> startedChats = new HashMap<>();
    private long nextUpdate;
    private Instant lastRead = Instant.EPOCH;
    private volatile String username;

    public TelegramBotAdapter(
            @Value("${telegram.enabled:false}") boolean enabled,
            @Value("${telegram.base-url:https://api.telegram.org}") String apiBaseUrl,
            @Value("${telegram.bot-token:}") String botToken
    ) {
        this.apiBaseUrl = apiBaseUrl.replaceAll("/+$", "");
        this.botToken = botToken.trim();
        this.enabled = enabled && !this.botToken.isEmpty();
        if (enabled && !this.enabled) {
            log.warn("Telegram alerts stay off: TELEGRAM_BOT_TOKEN is empty");
        }
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public String botUsername() {
        if (username == null) {
            username = call("getMe", Map.of()).path("username").asText();
        }
        return username;
    }

    @Override
    public boolean canReadMessages() {
        return call("getWebhookInfo", Map.of()).path("url").asText("").isEmpty();
    }

    @Override
    public void sendHtml(String chatId, String html) {
        call("sendMessage", Map.of(
                "chat_id", chatId,
                "text", html,
                "parse_mode", "HTML",
                "link_preview_options", Map.of("is_disabled", true)));
    }

    /** Telegram gives each message to one reader at a time, so only one read runs, and not too often. */
    @Override
    public synchronized Optional<TelegramChat> findChatByStartCode(String code) {
        Instant now = Instant.now();
        startedChats.values().removeIf(started -> started.at().isBefore(now.minus(CODE_LIFETIME)));
        if (!startedChats.containsKey(code) && lastRead.isBefore(now.minus(READ_PAUSE))) {
            lastRead = now;
            readStartCodes(now);
        }
        return Optional.ofNullable(startedChats.get(code)).map(StartedChat::chat);
    }

    private void readStartCodes(Instant now) {
        JsonNode updates;
        int reads = 0;
        do {
            // Asking for the next number tells Telegram to forget the ones before it.
            updates = call("getUpdates", Map.of("offset", nextUpdate, "timeout", 0, "allowed_updates", List.of("message")));
            for (JsonNode update : updates) {
                nextUpdate = update.path("update_id").asLong() + 1;
                Matcher start = START.matcher(update.path("message").path("text").asText("").trim());
                String chatId = update.path("message").path("chat").path("id").asText("");
                if (start.matches() && !chatId.isEmpty()) {
                    startedChats.put(start.group(1),
                            new StartedChat(new TelegramChat(chatId, title(update.path("message").path("chat"), chatId)), now));
                }
            }
        } while (updates.size() == 100 && ++reads < 10);
    }

    private String title(JsonNode chat, String id) {
        String person = (chat.path("first_name").asText("") + " " + chat.path("last_name").asText("")).trim();
        for (String name : List.of(chat.path("title").asText(""), person, chat.path("username").asText(""))) {
            if (!name.isBlank()) {
                return name;
            }
        }
        return id;
    }

    private JsonNode call(String method, Map<String, Object> body) {
        if (!enabled) {
            throw new AlertDeliveryException("Telegram alerts are switched off on this A8S server.", false);
        }
        HttpResponse<String> response;
        JsonNode answer;
        try {
            response = httpClient.send(HttpRequest.newBuilder(URI.create(apiBaseUrl + "/bot" + botToken + "/" + method))
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build(), HttpResponse.BodyHandlers.ofString());
            answer = json.readTree(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AlertDeliveryException("Telegram could not be reached. Try again.", true);
        } catch (IOException ex) {
            log.warn("Telegram {} failed: {}", method, ex.getClass().getSimpleName());
            throw new AlertDeliveryException("Telegram could not be reached. Try again.", true);
        }
        if (response.statusCode() == 200 && answer != null && answer.path("ok").asBoolean()) {
            return answer.path("result");
        }
        String reason = answer == null ? "" : answer.path("description").asText("");
        log.warn("Telegram {} answered {}: {}", method, response.statusCode(), reason);
        throw refusal(response.statusCode(), reason);
    }

    private AlertDeliveryException refusal(int status, String reason) {
        return switch (status) {
            case 401, 404 -> new AlertDeliveryException("Telegram does not accept the bot token of A8S. Check TELEGRAM_BOT_TOKEN.", false);
            case 403 -> new AlertDeliveryException("The bot may not write to this chat. Press Start in the bot, or add it to the group again.", false);
            case 409 -> new AlertDeliveryException("Another program already reads the messages of this bot, so A8S cannot find your chat. Enter the chat ID yourself.", false);
            case 429 -> new AlertDeliveryException("Telegram asks to wait. Try again in a minute.", true);
            default -> status >= 500
                    ? new AlertDeliveryException("Telegram has a problem right now. Try again.", true)
                    : new AlertDeliveryException(reason.contains("chat not found")
                            ? "Telegram cannot find this chat. Press Start in the bot, or add it to the group, and check the chat ID."
                            : "Telegram refused the message: " + (reason.isBlank() ? "status " + status : reason), false);
        };
    }
}
