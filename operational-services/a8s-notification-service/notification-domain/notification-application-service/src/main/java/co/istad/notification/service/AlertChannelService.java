package co.istad.notification.service;

import co.istad.a8scommoncore.exception.DomainException;
import co.istad.notification.service.dto.AlertChannel;
import co.istad.notification.service.dto.AlertChannelInput;
import co.istad.notification.service.dto.ClusterAlert;
import co.istad.notification.service.dto.TelegramChat;
import co.istad.notification.service.dto.TelegramLink;
import co.istad.notification.service.port.output.AlertChannelRepositoryPort;
import co.istad.notification.service.port.output.EmailNotificationPort;
import co.istad.notification.service.port.output.TelegramPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** The Telegram chats and email addresses an account chose for the alerts of its own clusters. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertChannelService {

    static final int MAX_CHANNELS = 10;
    private static final int MAX_DETAILS = 3000; // Telegram takes 4096 characters in one message
    private static final Duration TEST_PAUSE = Duration.ofSeconds(10);

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>\"]+@[^\\s@,;<>\"]+\\.[^\\s@,;<>\"]+$");
    private static final Pattern CHAT_ID = Pattern.compile("^(-?\\d{1,20}|@[A-Za-z]\\w{4,31})$");

    private final AlertChannelRepositoryPort repository;
    private final EmailNotificationPort emailPort;
    private final TelegramPort telegramPort;
    private final AlertCooldownTracker cooldownTracker;
    private final ClusterAlertSettingsService clusterAlertSettings;

    /** The same problem is reported again after this long while it lasts. */
    @Value("${a8s.alerts.channel-repeat-minutes:60}")
    private int repeatMinutes = 60;

    @Value("${a8s.frontend.base-url:https://app.seang.shop}")
    private String frontendBaseUrl = "https://app.seang.shop";

    private final Map<UUID, Instant> lastTests = new ConcurrentHashMap<>();
    private final Map<UUID, String> startCodes = new ConcurrentHashMap<>();

    public List<AlertChannel> list(UUID ownerId) {
        return repository.findAllByOwnerId(ownerId);
    }

    public AlertChannel create(UUID ownerId, AlertChannelInput input) {
        List<AlertChannel> existing = repository.findAllByOwnerId(ownerId);
        if (existing.size() >= MAX_CHANNELS) {
            throw new DomainException("You can have up to " + MAX_CHANNELS + " alert channels. Remove one first.");
        }
        return repository.save(build(UUID.randomUUID(), ownerId, input, null, existing));
    }

    public Optional<AlertChannel> update(UUID ownerId, UUID id, AlertChannelInput input) {
        return repository.findByIdAndOwnerId(id, ownerId)
                .map(saved -> repository.save(build(id, ownerId, input, saved, repository.findAllByOwnerId(ownerId))));
    }

    public void delete(UUID ownerId, UUID id) {
        repository.deleteByIdAndOwnerId(id, ownerId);
    }

    /** Sends a real message and fails with the reason when it did not go out. Empty when there is no such channel. */
    public Optional<AlertChannel> sendTest(UUID ownerId, UUID id) {
        Optional<AlertChannel> found = repository.findByIdAndOwnerId(id, ownerId);
        if (found.isEmpty()) {
            return found;
        }
        limitTests(ownerId);
        deliver(found.get(), new ClusterAlert(ownerId, null, "A8S", "TEST", false, null, "TEST", "TEST",
                "Test alert", "This channel works. Alerts about your clusters will arrive here."));
        return repository.findByIdAndOwnerId(id, ownerId);
    }

    /** A new private code each time, so an old link stops working. */
    public TelegramLink createTelegramLink(UUID ownerId) {
        if (!telegramPort.isEnabled()) {
            return new TelegramLink(false, false, null, null);
        }
        String bot = "https://t.me/" + telegramPort.botUsername();
        if (!telegramPort.canReadMessages()) {
            return new TelegramLink(true, false, bot, null);
        }
        String code = UUID.randomUUID().toString().replace("-", "");
        startCodes.put(ownerId, code);
        return new TelegramLink(true, true, bot + "?start=" + code, bot + "?startgroup=" + code);
    }

    /** Empty until this account pressed Start in the bot. */
    public Optional<TelegramChat> findLinkedChat(UUID ownerId) {
        String code = startCodes.get(ownerId);
        return code == null ? Optional.empty() : telegramPort.findChatByStartCode(code);
    }

    /** One channel that fails never stops the others. */
    public void dispatch(ClusterAlert alert) {
        if (alert.ownerId() == null) {
            return;
        }
        for (AlertChannel channel : repository.findAllByOwnerId(alert.ownerId())) {
            try {
                dispatchTo(channel, alert);
            } catch (AlertDeliveryException ex) {
                log.warn("Alert {} did not reach {} channel {}: {}", alert.alertKey(), channel.type(), channel.id(), ex.getMessage());
            } catch (RuntimeException ex) {
                log.error("Alert {} failed on channel {}", alert.alertKey(), channel.id(), ex);
            }
        }
    }

    private void dispatchTo(AlertChannel channel, ClusterAlert alert) {
        // Each channel remembers what it was told, so "resolved" only goes where the problem went.
        String key = channel.id() + "::" + alert.alertKey();
        if (alert.resolved()) {
            boolean wasTold = cooldownTracker.markResolvedAndWasActive(alert.clusterId(), key);
            if (wasTold && channel.enabled() && channel.sendResolved()) {
                deliver(channel, alert);
            }
            return;
        }
        if (!channel.enabled() || !channel.wants(alert.category()) || isMailedByClusterSettings(channel, alert)
                || !cooldownTracker.shouldFireAndRecord(alert.clusterId(), key, repeatMinutes)) {
            return;
        }
        try {
            deliver(channel, alert);
        } catch (AlertDeliveryException ex) {
            if (ex.isRetryable()) {
                cooldownTracker.markResolvedAndWasActive(alert.clusterId(), key); // try again on the next report
            }
            throw ex;
        }
    }

    /** The cluster's own "Email Alerts" already writes to this address. */
    private boolean isMailedByClusterSettings(AlertChannel channel, ClusterAlert alert) {
        return channel.type() == AlertChannel.Type.EMAIL
                && clusterAlertSettings.mails(alert.ownerId(), alert.clusterId(), alert.category(), channel.destination());
    }

    private void deliver(AlertChannel channel, ClusterAlert alert) {
        try {
            if (channel.type() == AlertChannel.Type.TELEGRAM) {
                telegramPort.sendHtml(channel.destination(), telegramText(alert));
            } else {
                emailPort.deliverEmail(channel.destination(),
                        "[" + alert.badge() + "] " + alert.displayName() + " — " + alert.summary(),
                        clusterAlertSettings.buildAlertHtml(alert.badge(), alert.displayName(), alert.clusterMode(),
                                alert.summary(), alert.details(), "Sent to your alert channel \"" + channel.name() + "\"",
                                frontendBaseUrl + "/clusters"));
            }
        } catch (DomainException ex) {
            repository.recordFailure(channel.id(), ex.getMessage());
            throw ex;
        }
        repository.recordSent(channel.id(), Instant.now());
    }

    private String telegramText(ClusterAlert alert) {
        String details = alert.details() == null ? "" : alert.details().trim();
        if (details.length() > MAX_DETAILS) {
            details = details.substring(0, MAX_DETAILS) + "…";
        }
        return "<b>[" + escape(alert.badge()) + "] " + escape(alert.displayName()) + "</b>\n"
                + escape(alert.summary())
                + (details.isEmpty() ? "" : "\n\n" + escape(details))
                + "\n\n<a href=\"" + escape(frontendBaseUrl) + "/clusters\">Open A8S</a>";
    }

    private AlertChannel build(UUID id, UUID ownerId, AlertChannelInput input, AlertChannel saved, List<AlertChannel> all) {
        AlertChannel.Type type = saved != null ? saved.type() : input.type();
        if (type == null) {
            throw new DomainException("Choose Email or Telegram.");
        }
        String destination = input.destination() == null ? "" : input.destination().trim();
        if (type == AlertChannel.Type.EMAIL) {
            destination = destination.toLowerCase(Locale.ROOT);
            if (destination.length() > 254 || !EMAIL.matcher(destination).matches()) {
                throw new DomainException("Enter a valid email address.");
            }
        } else {
            if (!CHAT_ID.matcher(destination).matches()) {
                throw new DomainException("Enter a valid chat ID, for example 123456789 or -1001234567890.");
            }
            if (saved == null && !telegramPort.isEnabled()) {
                throw new DomainException("Telegram alerts are switched off on this A8S server.");
            }
        }
        String target = destination;
        if (all.stream().anyMatch(c -> !c.id().equals(id) && c.type() == type && c.destination().equalsIgnoreCase(target))) {
            throw new DomainException("You already have a channel for " + target + ".");
        }
        String name = input.name() == null ? "" : input.name().trim();
        if (name.length() > 80) {
            throw new DomainException("Use a name of up to 80 characters.");
        }
        Instant now = Instant.now();
        return new AlertChannel(id, ownerId, type, name.isEmpty() ? destination : name, destination,
                input.enabled(), input.alertOnDisconnect(), input.alertOnNodeUnhealthy(), input.alertOnPodCrash(),
                input.alertOnMetricThreshold(), input.alertOnLifecycle(), input.sendResolved(),
                saved != null ? saved.createdAt() : now, now,
                saved != null ? saved.lastSentAt() : null,
                null); // an edit is the user's answer to the last error
    }

    /** A test goes to any address the user typed, so it must not become a way to flood someone. */
    private void limitTests(UUID ownerId) {
        Instant now = Instant.now();
        Instant used = lastTests.merge(ownerId, now, (before, next) ->
                Duration.between(before, next).compareTo(TEST_PAUSE) < 0 ? before : next);
        if (used != now) {
            throw new DomainException("Wait a few seconds before you send another test.");
        }
    }

    private String escape(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
