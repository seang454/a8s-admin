package co.istad.dns.infrastructure.cloudflare.adapter;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudflareDnsAdapterTest {

    private final List<String> writes = new ArrayList<>();
    private String existing = "";
    private int status = 200;
    private HttpServer cloudflare;

    @BeforeEach
    void start() throws Exception {
        cloudflare = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloudflare.createContext("/zones/zone/dns_records", exchange -> {
            String method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!method.equals("GET")) writes.add(method + " " + body);
            byte[] answer = (method.equals("GET") ? "{\"result\":[" + existing + "]}" : "{\"result\":{\"id\":\"r1\"}}").getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        cloudflare.start();
    }

    @AfterEach
    void stop() {
        cloudflare.stop(0);
    }

    private String create(String token) {
        return new CloudflareDnsAdapter(token, "zone", "http://127.0.0.1:" + cloudflare.getAddress().getPort())
                .createRecord("*.c-422c5b94.seang.shop", "A", "103.78.129.232", 1, false);
    }

    @Test
    void theRecordPointsStraightToTheServer() {
        assertEquals("r1", create("t"));
        assertTrue(writes.getFirst().startsWith("POST ") && writes.getFirst().contains("\"proxied\":false")
                && writes.getFirst().contains("\"content\":\"103.78.129.232\""), writes.toString());
    }

    @Test
    void anExistingRecordIsChangedNotDoubled() {
        existing = "{\"id\":\"r1\"}";
        create("t");
        assertEquals(1, writes.size());
        assertTrue(writes.getFirst().startsWith("PUT "));
    }

    @Test
    void aRecordThatWasNotWrittenIsAnError() {
        assertThrows(IllegalStateException.class, () -> create(""));
        assertTrue(writes.isEmpty());
        status = 403;
        assertThrows(IllegalStateException.class, () -> create("t"));
    }
}
