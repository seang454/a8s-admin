package co.istad.cluster.application.agent;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Runs one shell script in a container of a connected cluster and waits for its end. */
@Component
@RequiredArgsConstructor
public class PodCommandRunner {

    private static final int MAX_OUTPUT_BYTES = 1024 * 1024;

    private final AgentSessionRegistry registry;

    /** @param error why the script did not run to its end; null when it did */
    public record Result(Integer exitCode, String output, String error) {}

    public Result run(UUID clusterId, String namespace, String pod, String container, String script, Duration timeout) {
        if (!registry.supportsExec(clusterId)) {
            return new Result(null, "", registry.isConnected(clusterId)
                    ? "The A8S agent on this cluster is too old to run commands. Update it."
                    : "The cluster is not connected right now.");
        }
        String mark = "a8s" + UUID.randomUUID().toString().replace("-", "");
        byte[] input = script.getBytes(StandardCharsets.UTF_8);
        // The script goes in as input: a command would show its passwords in the log of the Kubernetes API.
        // The agent drops input that comes before the shell runs, so the shell asks for it.
        List<String> command = List.of("sh", "-c",
                "echo " + mark + "-ready; script=$(head -c " + input.length + "); sh -c \"$script\" </dev/null; code=$?; echo; echo "
                        + mark + "-exit:$code.");

        String session = UUID.randomUUID().toString();
        CompletableFuture<Result> result = new CompletableFuture<>();
        AgentSessionRegistry.ExecListener listener = new AgentSessionRegistry.ExecListener() {
            private final Pattern end = Pattern.compile("\\n?" + mark + "-exit:(\\d+)\\.");
            private final ByteArrayOutputStream seen = new ByteArrayOutputStream();
            private boolean sent;

            @Override
            public synchronized void onOutput(byte[] data) {
                if (seen.size() > MAX_OUTPUT_BYTES) {
                    result.complete(new Result(null, "", "The answer is too long."));
                    return;
                }
                seen.writeBytes(data);
                String text = seen.toString(StandardCharsets.UTF_8);
                int ready = text.indexOf(mark + "-ready");
                if (ready < 0) {
                    return;
                }
                if (!sent) {
                    sent = true;
                    registry.sendExecInput(clusterId, session, input);
                }
                Matcher finished = end.matcher(text);
                if (finished.find()) {
                    String output = text.substring(ready + mark.length() + "-ready".length(), finished.start()).strip();
                    result.complete(new Result(Integer.parseInt(finished.group(1)), output, null));
                }
            }

            @Override
            public synchronized void onClosed(String error) {
                String text = seen.toString(StandardCharsets.UTF_8).strip();
                result.complete(new Result(null, "", error != null && !error.isBlank() ? error
                        : text.contains(mark) || text.isEmpty() ? "The connection to the container ended too early." : text));
            }
        };

        if (!registry.openExec(clusterId, session, namespace, pod, container, command, false, listener)) {
            return new Result(null, "", "The cluster is not connected right now.");
        }
        try {
            return result.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            return new Result(null, "", "The database did not answer in time.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Result(null, "", "Interrupted.");
        } catch (java.util.concurrent.ExecutionException ex) {
            throw new IllegalStateException(ex.getCause());
        } finally {
            registry.closeExec(clusterId, session);
        }
    }
}
