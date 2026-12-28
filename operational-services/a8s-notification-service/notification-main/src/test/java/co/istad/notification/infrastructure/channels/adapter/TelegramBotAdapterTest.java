package co.istad.notification.infrastructure.channels.adapter;

import co.istad.notification.service.AlertDeliveryException;
import co.istad.notification.service.dto.TelegramChat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TelegramBotAdapterTest {

    private HttpServer server;
    private TelegramBotAdapter adapter;
    private volatile String path;
    private volatile String received;
    private volatile int status = 200;
    private volatile String answer = "{\"ok\":true,\"result\":{}}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            path = exchange.getRequestURI().getPath();
            received = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        adapter = new TelegramBotAdapter(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/", "1:secret");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sendsTheMessage() throws Exception {
        adapter.sendHtml("-100", "<b>hi</b> ខ្មែរ");

        JsonNode body = new ObjectMapper().readTree(received);
        assertEquals("/bot1:secret/sendMessage", path);
        assertEquals("-100", body.path("chat_id").asText());
        assertEquals("<b>hi</b> ខ្មែរ", body.path("text").asText());
        assertEquals("HTML", body.path("parse_mode").asText());
    }

    @Test
    void findsOnlyTheChatThatSentTheCode() throws Exception {
        String mine = "a".repeat(32);
        String theirs = "b".repeat(32);
        answer = """
                {"ok":true,"result":[
                  {"update_id":8,"message":{"text":"/start %s","chat":{"id":42,"first_name":"Dara"}}},
                  {"update_id":9,"message":{"text":"/start@a8s_bot %s","chat":{"id":-1001,"title":"Ops"}}},
                  {"update_id":10,"message":{"text":"hello","chat":{"id":5,"first_name":"Stranger"}}}]}""".formatted(theirs, mine);

        assertEquals(new TelegramChat("-1001", "Ops"), adapter.findChatByStartCode(mine).orElseThrow());
        assertEquals("42", adapter.findChatByStartCode(theirs).orElseThrow().id());

        path = null;
        assertTrue(adapter.findChatByStartCode("c".repeat(32)).isEmpty());
        assertNull(path, "Telegram must not be asked again right away");
    }

    @Test
    void seesWhenAnotherProgramReadsTheBot() {
        answer = "{\"ok\":true,\"result\":{\"url\":\"\"}}";
        assertTrue(adapter.canReadMessages());
        answer = "{\"ok\":true,\"result\":{\"url\":\"https://weather.example/hook\"}}";
        assertFalse(adapter.canReadMessages());
    }

    @Test
    void staysOffWithoutATokenOrWhenSwitchedOff() {
        assertFalse(new TelegramBotAdapter(true, "http://127.0.0.1", " ").isEnabled());
        TelegramBotAdapter off = new TelegramBotAdapter(false, "http://127.0.0.1", "1:secret");
        assertFalse(off.isEnabled());
        assertThrows(AlertDeliveryException.class, () -> off.sendHtml("42", "x"));
    }

    @Test
    void saysWhyTelegramRefused() {
        assertRefused(401, "Unauthorized", "bot token", false);
        assertRefused(400, "Bad Request: chat not found", "Press Start", false);
        assertRefused(403, "Forbidden: bot was blocked by the user", "may not write", false);
        assertRefused(429, "Too Many Requests", "wait", true);
        assertRefused(502, "Bad Gateway", "right now", true);
    }

    @Test
    void neverShowsTheTokenWhenTelegramIsAway() {
        server.stop(0);

        AlertDeliveryException error = assertThrows(AlertDeliveryException.class, () -> adapter.sendHtml("42", "x"));

        assertTrue(error.isRetryable());
        assertFalse(error.getMessage().contains("secret"));
    }

    private void assertRefused(int code, String description, String expected, boolean retryable) {
        status = code;
        answer = "{\"ok\":false,\"description\":\"" + description + "\"}";
        AlertDeliveryException error = assertThrows(AlertDeliveryException.class, () -> adapter.sendHtml("42", "x"));
        assertTrue(error.getMessage().contains(expected), error.getMessage());
        assertEquals(retryable, error.isRetryable());
    }
}
