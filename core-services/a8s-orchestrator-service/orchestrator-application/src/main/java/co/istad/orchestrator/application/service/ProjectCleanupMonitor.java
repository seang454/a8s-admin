package co.istad.orchestrator.application.service;

import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import co.istad.orchestrator.service.port.output.PipelineEventPublisherPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Follows the Jenkins build that removes a deleted project and tells the owner when it fails.
 * The project is already gone from the UI by then, so nothing else would show that its pods
 * are still running. Watches live in memory: a restart of this service drops them.
 */
@Component
@Slf4j
public class ProjectCleanupMonitor {

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(5);
    private static final Duration MAX_WATCH = Duration.ofMinutes(45);
    private static final int MAX_TAIL_CHARS = 4_000;
    private static final int MAX_REASON_CHARS = 300;
    /** The Jenkins adapter reports these when it could not read the build, not when the build ended. */
    private static final Set<String> UNREADABLE_RESULTS = Set.of("ERROR", "UNKNOWN");

    private final PipelineEventPublisherPort eventPublisher;
    private final Duration pollInterval;
    private final Duration maxWatch;

    @Autowired
    public ProjectCleanupMonitor(PipelineEventPublisherPort eventPublisher) {
        this(eventPublisher, POLL_INTERVAL, MAX_WATCH);
    }

    ProjectCleanupMonitor(PipelineEventPublisherPort eventPublisher, Duration pollInterval, Duration maxWatch) {
        this.eventPublisher = eventPublisher;
        this.pollInterval = pollInterval;
        this.maxWatch = maxWatch;
    }

    public record CleanupTarget(UUID projectId, String ownerId, String projectName) {}

    /** @param onEnd gets null when the build worked, otherwise what went wrong */
    public Thread watch(JenkinsPipelinePort jenkins, JenkinsPipelinePort.JenkinsTriggerResult build, CleanupTarget target,
                        Consumer<String> onEnd) {
        return Thread.ofVirtual().name("project-cleanup-" + target.projectId()).start(() -> onEnd.accept(follow(jenkins, build, target)));
    }

    private String follow(JenkinsPipelinePort jenkins, JenkinsPipelinePort.JenkinsTriggerResult build, CleanupTarget target) {
        if (build.queueItemId() == null) {
            log.warn("Cannot follow cleanup of project '{}': Jenkins returned no queue item", target.projectName());
            return "Jenkins did not say whether it worked.";
        }
        long deadline = System.nanoTime() + maxWatch.toNanos();
        Integer buildNumber = null;
        long offset = 0L;
        String tail = "";
        try {
            while (System.nanoTime() < deadline) {
                JenkinsPipelinePort.JenkinsLogChunk chunk =
                        jenkins.fetchProgressiveLogs(build.jobName(), build.queueItemId(), buildNumber, offset);
                if (chunk.buildNumber() != null) {
                    buildNumber = chunk.buildNumber();
                }
                if (chunk.text() != null) {
                    tail = lastChars(tail + chunk.text(), MAX_TAIL_CHARS);
                }
                offset = chunk.nextOffset();

                boolean finished = !chunk.moreData() && !chunk.queued()
                        && chunk.result() != null && !UNREADABLE_RESULTS.contains(chunk.result());
                if (finished) {
                    return report(chunk.result(), buildNumber, tail, build, target);
                }
                Thread.sleep(pollInterval);
            }
            return publishFailure(target, "Jenkins did not report a result in time. Check the "
                    + build.jobName() + " job" + buildLabel(buildNumber) + ".");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "A8S stopped before Jenkins was done.";
        } catch (Exception ex) {
            log.error("Stopped following cleanup of project '{}': {}", target.projectName(), ex.getMessage());
            return publishFailure(target, "Its result could not be read from Jenkins.");
        }
    }

    private String report(String result, Integer buildNumber, String tail,
                        JenkinsPipelinePort.JenkinsTriggerResult build, CleanupTarget target) {
        if ("SUCCESS".equalsIgnoreCase(result)) {
            log.info("Cleanup of project '{}' finished in {}{}", target.projectName(), build.jobName(), buildLabel(buildNumber));
            return null;
        }
        return publishFailure(target, build.jobName() + buildLabel(buildNumber) + " ended with " + result + lastError(tail));
    }

    private String publishFailure(CleanupTarget target, String reason) {
        log.error("Cleanup of deleted project '{}' ({}) failed: {}", target.projectName(), target.projectId(), reason);
        try {
            eventPublisher.publishProjectCleanupFailed(target.projectId(), target.ownerId(), target.projectName(), reason);
        } catch (Exception ex) {
            log.error("Could not publish the cleanup failure of project '{}': {}", target.projectName(), ex.getMessage());
        }
        return reason;
    }

    private static String buildLabel(Integer buildNumber) {
        return buildNumber != null ? " #" + buildNumber : "";
    }

    /** Jenkins ends a failed declarative build with one "ERROR: ..." line, which names the cause. */
    private static String lastError(String log) {
        String found = null;
        for (String line : log.split("\\R")) {
            if (line.startsWith("ERROR:")) {
                found = line.substring("ERROR:".length()).trim();
            }
        }
        if (found == null || found.isBlank()) {
            return ".";
        }
        return ": " + (found.length() > MAX_REASON_CHARS ? found.substring(0, MAX_REASON_CHARS) + "..." : found);
    }

    private static String lastChars(String value, int max) {
        return value.length() <= max ? value : value.substring(value.length() - max);
    }
}
