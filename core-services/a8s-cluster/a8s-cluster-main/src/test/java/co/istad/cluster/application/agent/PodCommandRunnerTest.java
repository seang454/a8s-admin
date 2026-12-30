package co.istad.cluster.application.agent;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class PodCommandRunnerTest {

    private static final Duration SOON = Duration.ofMillis(300);
    private final List<String> steps = new ArrayList<>();

    /** Plays the agent and the shell in the container. */
    private final class FakeAgent extends AgentSessionRegistry {
        private final String[] answers;
        private ExecListener listener;
        private String mark;

        private FakeAgent(String... answers) {
            super(null);
            this.answers = answers;
        }

        @Override
        public boolean supportsExec(UUID clusterId) {
            return true;
        }

        @Override
        public boolean openExec(UUID clusterId, String session, String namespace, String pod, String container,
                                List<String> command, boolean terminal, ExecListener listener) {
            assertThat(terminal).isFalse();
            assertThat(command.toString()).doesNotContain("secret");
            Matcher found = Pattern.compile("(a8s[0-9a-f]{32})-ready").matcher(command.get(2));
            assertThat(found.find()).isTrue();
            mark = found.group(1);
            this.listener = listener;
            say(mark.substring(0, 9));
            assertThat(steps).isEmpty();
            say(mark.substring(9) + "-ready\n");
            return true;
        }

        private void say(String text) {
            listener.onOutput(text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void sendExecInput(UUID clusterId, String session, byte[] data) {
            steps.add("input " + new String(data, StandardCharsets.UTF_8));
            for (String answer : answers) {
                if (answer == null) {
                    listener.onClosed("");
                } else {
                    say(answer.replace("MARK", mark));
                }
            }
        }

        @Override
        public void closeExec(UUID clusterId, String session) {
            steps.add("closed");
        }
    }

    private PodCommandRunner.Result run(String... answers) {
        steps.clear();
        return new PodCommandRunner(new FakeAgent(answers)).run(UUID.randomUUID(), "ws", "shop-0", "mysql", "echo secret", SOON);
    }

    @Test
    void sendsTheScriptOnceTheShellIsReadyAndReadsItsEnd() {
        assertThat(run("hel", "lo\n\nMARK-ex", "it:3", ".\n")).isEqualTo(new PodCommandRunner.Result(3, "hello", null));
        assertThat(steps).containsExactly("input echo secret", "closed");
    }

    @Test
    void neverCallsAnUnfinishedScriptASuccess() {
        assertThat(run("working").error()).isEqualTo("The database did not answer in time.");
        PodCommandRunner.Result broken = run("working", null);
        assertThat(broken.exitCode()).isNull();
        assertThat(broken.error()).contains("ended too early");
    }
}
