package co.istad.notification.service;

import co.istad.a8scommoncore.exception.DomainException;
import co.istad.notification.service.dto.AlertChannel;
import co.istad.notification.service.dto.AlertChannel.Type;
import co.istad.notification.service.dto.AlertChannelInput;
import co.istad.notification.service.dto.ClusterAlert;
import co.istad.notification.service.dto.ClusterAlertSettings;
import co.istad.notification.service.dto.TelegramChat;
import co.istad.notification.service.dto.TelegramLink;
import co.istad.notification.service.port.output.AlertChannelRepositoryPort;
import co.istad.notification.service.port.output.ClusterAlertSettingsRepositoryPort;
import co.istad.notification.service.port.output.EmailNotificationPort;
import co.istad.notification.service.port.output.TelegramPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlertChannelServiceTest {

    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID CLUSTER = UUID.randomUUID();

    private final Repo repo = new Repo();
    private final List<String> sent = new ArrayList<>();
    private final ClusterAlertSettingsRepositoryPort settings = mock(ClusterAlertSettingsRepositoryPort.class);
    private final Map<String, TelegramChat> started = new LinkedHashMap<>();
    private boolean telegramEnabled = true;
    private boolean telegramReads = true;
    private AlertDeliveryException telegramFailure;
    private AlertChannelService service;

    @BeforeEach
    void setUp() {
        when(settings.findByWorkspaceIdAndClusterId(any(), any())).thenReturn(Optional.empty());
        when(settings.findWorkspaceDefault(any())).thenReturn(Optional.empty());
        EmailNotificationPort email = new EmailNotificationPort() {
            public void sendEmail(String to, String subject, String html) {
                throw new AssertionError("a channel must know whether its email went out");
            }

            public void deliverEmail(String to, String subject, String html) {
                sent.add(to + " | " + subject);
            }
        };
        TelegramPort telegram = new TelegramPort() {
            public boolean isEnabled() {
                return telegramEnabled;
            }

            public String botUsername() {
                return "a8s_bot";
            }

            public boolean canReadMessages() {
                return telegramReads;
            }

            public void sendHtml(String chatId, String html) {
                if (telegramFailure != null) {
                    throw telegramFailure;
                }
                sent.add(chatId + " | " + html);
            }

            public Optional<TelegramChat> findChatByStartCode(String code) {
                return Optional.ofNullable(started.get(code));
            }
        };
        AlertCooldownTracker tracker = new AlertCooldownTracker();
        service = new AlertChannelService(repo, email, telegram, tracker,
                new ClusterAlertSettingsService(settings, tracker, null, null));
    }

    @Test
    void sendsAProblemOnceAndThenThatItIsResolved() {
        service.create(OWNER, telegram("42"));
        service.create(OWNER, email("Dara@Example.com"));

        service.dispatch(alert(false, "POD", "Affected pods:\n- ws-1/<api> & co"));
        service.dispatch(alert(false, "POD", "Affected pods:\n- ws-1/<api> & co"));

        assertEquals(2, sent.size());
        assertTrue(sent.get(0).startsWith("42 | <b>[WARNING] prod</b>\n1 Pod(s) Crashing"));
        assertTrue(sent.get(0).contains("ws-1/&lt;api&gt; &amp; co"));
        assertEquals("dara@example.com | [WARNING] prod — 1 Pod(s) Crashing", sent.get(1));

        service.dispatch(alert(true, "POD", ""));
        service.dispatch(alert(true, "POD", ""));

        assertEquals(4, sent.size());
        assertTrue(sent.get(2).contains("[RESOLVED] prod"));
    }

    @Test
    void sendsOnlyWhatTheChannelAskedFor() {
        service.create(OWNER, new AlertChannelInput(Type.TELEGRAM, "", "42", true, true, true, false, true, true, true));
        service.create(OWNER, new AlertChannelInput(Type.TELEGRAM, "", "43", false, true, true, true, true, true, true));

        service.dispatch(alert(false, "POD", ""));
        assertTrue(sent.isEmpty());

        service.dispatch(alert(false, "NODE", ""));
        assertEquals(1, sent.size());
        assertTrue(sent.get(0).startsWith("42 |"));
    }

    @Test
    void neverSendsAnotherAccountsAlerts() {
        service.create(UUID.randomUUID(), telegram("42"));

        service.dispatch(alert(false, "POD", ""));

        assertTrue(sent.isEmpty());
    }

    @Test
    void triesAgainAfterAPassingProblemButNotAfterAWrongToken() {
        UUID id = service.create(OWNER, telegram("42")).id();

        telegramFailure = new AlertDeliveryException("Telegram could not be reached. Try again.", true);
        service.dispatch(alert(false, "POD", ""));
        assertEquals("Telegram could not be reached. Try again.", repo.rows.get(id).lastError());

        telegramFailure = null;
        service.dispatch(alert(false, "POD", ""));
        assertEquals(1, sent.size());
        assertNull(repo.rows.get(id).lastError());

        telegramFailure = new AlertDeliveryException("no such token", false);
        service.dispatch(alert(false, "NODE", ""));
        telegramFailure = null;
        service.dispatch(alert(false, "NODE", ""));
        assertEquals(1, sent.size());
    }

    @Test
    void doesNotMailTwiceWhenTheClusterAlreadyMailsTheSameAddress() {
        service.create(OWNER, email("dara@example.com"));
        when(settings.findByWorkspaceIdAndClusterId(OWNER, CLUSTER)).thenReturn(Optional.of(new ClusterAlertSettings(
                UUID.randomUUID(), OWNER, CLUSTER, true, List.of("Dara@example.com"), true, true, true, true, true, 15, true, null)));

        service.dispatch(alert(false, "POD", ""));

        assertTrue(sent.isEmpty());
    }

    @Test
    void aPrivateCodeOnlyFindsTheAccountsOwnChat() {
        UUID other = UUID.randomUUID();
        String mine = service.createTelegramLink(OWNER).chatUrl();
        String theirs = service.createTelegramLink(other).chatUrl();
        assertTrue(mine.startsWith("https://t.me/a8s_bot?start="));
        started.put(theirs.substring(theirs.indexOf('=') + 1), new TelegramChat("7", "Someone else"));

        assertTrue(service.findLinkedChat(OWNER).isEmpty());
        assertEquals("7", service.findLinkedChat(other).orElseThrow().id());
        assertTrue(service.findLinkedChat(UUID.randomUUID()).isEmpty());
    }

    @Test
    void asksForTheChatIdWhenAnotherProgramReadsTheBot() {
        telegramReads = false;

        TelegramLink link = service.createTelegramLink(OWNER);

        assertTrue(link.available());
        assertFalse(link.findsChat());
        assertEquals("https://t.me/a8s_bot", link.chatUrl());
    }

    @Test
    void saysWhenTelegramIsSwitchedOff() {
        telegramEnabled = false;

        assertFalse(service.createTelegramLink(OWNER).available());
        assertThrows(DomainException.class, () -> service.create(OWNER, telegram("42")));
    }

    @Test
    void changesAndTestsAChannel() {
        AlertChannel saved = service.create(OWNER, telegram("42"));

        service.update(OWNER, saved.id(), telegram("43")).orElseThrow();
        service.sendTest(OWNER, saved.id());

        assertTrue(sent.get(0).startsWith("43 | <b>[TEST] A8S</b>"));
    }

    @Test
    void anotherAccountCannotUseAChannel() {
        UUID id = service.create(OWNER, telegram("42")).id();
        UUID stranger = UUID.randomUUID();

        assertTrue(service.update(stranger, id, telegram("1")).isEmpty());
        assertTrue(service.sendTest(stranger, id).isEmpty());
        service.delete(stranger, id);
        assertEquals(1, service.list(OWNER).size());
    }

    @Test
    void refusesWrongInput() {
        assertThrows(DomainException.class, () -> service.create(OWNER, email("not-an-address")));
        assertThrows(DomainException.class, () -> service.create(OWNER, email("a@b.com,c@d.com")));
        assertThrows(DomainException.class, () -> service.create(OWNER, telegram("my chat")));
        service.create(OWNER, email("a@b.com"));
        assertThrows(DomainException.class, () -> service.create(OWNER, email("A@b.com")));
    }

    @Test
    void doesNotAllowManyTestsInARow() {
        UUID id = service.create(OWNER, email("a@b.com")).id();
        service.sendTest(OWNER, id);
        assertThrows(DomainException.class, () -> service.sendTest(OWNER, id));
        assertEquals(1, sent.size());
    }

    private static ClusterAlert alert(boolean resolved, String category, String details) {
        return new ClusterAlert(OWNER, CLUSTER, "prod", "BYOC", resolved, category, resolved ? "RESOLVED" : "WARNING",
                category + "_UNHEALTHY", "1 Pod(s) Crashing", details);
    }

    private static AlertChannelInput telegram(String chatId) {
        return new AlertChannelInput(Type.TELEGRAM, "", chatId, true, true, true, true, true, true, true);
    }

    private static AlertChannelInput email(String address) {
        return new AlertChannelInput(Type.EMAIL, "", address, true, true, true, true, true, true, true);
    }

    private static class Repo implements AlertChannelRepositoryPort {
        final Map<UUID, AlertChannel> rows = new LinkedHashMap<>();

        public List<AlertChannel> findAllByOwnerId(UUID ownerId) {
            return rows.values().stream().filter(c -> c.ownerId().equals(ownerId)).toList();
        }

        public Optional<AlertChannel> findByIdAndOwnerId(UUID id, UUID ownerId) {
            return Optional.ofNullable(rows.get(id)).filter(c -> c.ownerId().equals(ownerId));
        }

        public AlertChannel save(AlertChannel channel) {
            rows.put(channel.id(), channel);
            return channel;
        }

        public void deleteByIdAndOwnerId(UUID id, UUID ownerId) {
            findByIdAndOwnerId(id, ownerId).ifPresent(c -> rows.remove(id));
        }

        public void recordSent(UUID id, Instant sentAt) {
            rows.computeIfPresent(id, (k, c) -> result(c, sentAt, null));
        }

        public void recordFailure(UUID id, String error) {
            rows.computeIfPresent(id, (k, c) -> result(c, c.lastSentAt(), error));
        }

        private AlertChannel result(AlertChannel c, Instant sentAt, String error) {
            return new AlertChannel(c.id(), c.ownerId(), c.type(), c.name(), c.destination(), c.enabled(),
                    c.alertOnDisconnect(), c.alertOnNodeUnhealthy(), c.alertOnPodCrash(), c.alertOnMetricThreshold(),
                    c.alertOnLifecycle(), c.sendResolved(), c.createdAt(), c.updatedAt(), sentAt, error);
        }
    }
}
