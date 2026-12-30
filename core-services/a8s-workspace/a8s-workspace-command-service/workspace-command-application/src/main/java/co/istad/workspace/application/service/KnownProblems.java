package co.istad.workspace.application.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds in a log why a deployment failed. The errors and what helps against them are in known-problems.json.
 * In a build the first one of that list counts, because one mistake often causes others. An app writes about small
 * problems too and goes on, so there the latest one counts, and the weak ones only when there is no other.
 */
@Component
public class KnownProblems {

    /**
     * @param title    may contain {0}, {1}: the values belong there. The website translates both title and steps.
     * @param owner    who can solve it: project, cluster, platform or unknown
     * @param action   the page or button that helps: environment, new or redeploy; null when there is none
     * @param evidence the line of the log that says it, without secrets; empty when there is none
     */
    public record Problem(String id, String title, List<String> values, List<String> steps, String owner, String action, String evidence) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RuleText(String id, List<String> match, String unless, String title, List<String> steps, String owner, String action,
                            String evidence, String hide, boolean weak) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record File(List<RuleText> build, List<RuleText> app) {}

    private record Rule(RuleText text, List<Pattern> match, Pattern unless, Pattern hide) {}

    private static final int MAX_LINE = 2_000;
    private static final int MAX_EVIDENCE = 300;

    private static final Pattern COLORS = Pattern.compile("\\x1b\\[[0-9;?]*[A-Za-z]");
    /** What Jenkins and Docker write in front of a line: the time, the step and its seconds. */
    private static final Pattern PREFIX = Pattern.compile("^(?:\\[\\d{4}-\\d\\d-\\d\\dT[\\d:.]+Z] ?)?(?:#\\d+ )?(?:\\d+\\.\\d+ )?");
    /** Commands that are only repeated, and they contain the words of errors that did not happen. */
    private static final Pattern REPEATED_COMMAND = Pattern.compile(
            "^(?:#\\d+ \\[| > \\[|\\+ |\\s*\\d+ \\| |-{6,}|\\[Pipeline]|Stage \"|(?:#\\d+ )?ERROR: (?:process \"|failed to build: ))");
    private static final Pattern ERROR_LINE = Pattern.compile("(?i)(?:\\b\\w*(?:error|exception)\\b[^\\w-]|^E: |\\bfatal\\b|\\berr!|^panic:|\\bcritical\\b|traceback)");
    /** Lines about errors that explain nothing, and those of the code check, which does not stop a deployment. */
    private static final Pattern EMPTY_TALK = Pattern.compile("(?i)(?:script returned exit code|deployment failed\\.|a complete log of this run|for a full report"
            + "|did not complete successfully|baseline-browser-mapping|^\\d\\d:\\d\\d:\\d\\d\\.\\d+ |npm (?:error|err!)\\s*$|\\b(?:0|no) errors?\\b"
            + "|catchError|kube-probe|^\\s+at |^\\s*Traceback|due to earlier failure)");

    private static final List<Pattern> SECRETS = List.of(
            Pattern.compile("(?i)((?:password|passwd|pwd|secret|token|api[_-]?key|app_key|private[_-]?key|credential)\\w*[\"']?\\s*[=:]\\s*[\"']?)[^\\s\"',;]+"),
            Pattern.compile("(?i)(authorization[\"']?\\s*[=:]\\s*[\"']?(?:bearer |basic )?)[^\\s\"',;]+"),
            Pattern.compile("(://)[^/\\s@]+(?=@)"),
            Pattern.compile("()\\bbase64:[A-Za-z0-9+/=]{16,}"),
            Pattern.compile("()\\b(?:gh[pousr]_|github_pat_|glpat-|sk-|AKIA|eyJ)[\\w.-]{8,}"),
            Pattern.compile("()\\b[A-Za-z0-9+_-]{40,}={0,2}"));

    private final List<Rule> build;
    private final List<Rule> app;

    public KnownProblems() {
        try (InputStream file = KnownProblems.class.getResourceAsStream("/known-problems.json")) {
            File texts = new ObjectMapper().readValue(file, File.class);
            build = texts.build().stream().map(KnownProblems::compile).toList();
            app = texts.app().stream().map(KnownProblems::compile).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static Rule compile(RuleText text) {
        return new Rule(text, text.match().stream().map(Pattern::compile).toList(),
                text.unless() == null ? null : Pattern.compile(text.unless()), text.hide() == null ? null : Pattern.compile(text.hide()));
    }

    /** Why a build failed. Always an answer: without a known reason it is the line that says most. */
    public Problem inBuild(String log, Collection<String> secrets) {
        List<String> lines = clean(log);
        return find(build, lines, false, secrets).orElseGet(() -> new Problem("unknown-build", "The build stopped with an error that A8S does not know yet.",
                List.of(), List.of("The line below usually says what is wrong. Searching the web for it often helps.",
                "If it names a file of your project, start there."), "unknown", null, lastError(lines, secrets)));
    }

    /**
     * Why an installed app does not run, or empty when neither the log nor the cluster says so.
     *
     * @param reason what the cluster calls the state of the app, such as OOMKilled
     */
    public Optional<Problem> inApp(String log, String reason, Collection<String> secrets) {
        List<String> lines = new ArrayList<>(clean(log));
        if (StringUtils.hasText(reason)) {
            lines.add("state " + reason);
        }
        List<Rule> strong = app.stream().filter(rule -> !rule.text().weak()).toList();
        List<Rule> weak = app.stream().filter(rule -> rule.text().weak()).toList();
        return find(strong, lines, true, secrets).or(() -> find(weak, lines, false, secrets));
    }

    /** The last line of an app's log that looks like an error; empty when there is none. */
    public String lastErrorOf(String log, Collection<String> secrets) {
        return lastError(clean(log), secrets);
    }

    private static Optional<Problem> find(List<Rule> rules, List<String> lines, boolean latest, Collection<String> secrets) {
        int newestLine = -1;
        Problem newest = null;
        for (Rule rule : rules) {
            if (rule.unless() != null && lines.stream().anyMatch(line -> rule.unless().matcher(line).find())) {
                continue;
            }
            for (Pattern pattern : rule.match()) {
                // From the end when the latest line counts, and then only as far as it is newer than what was found
                for (int step = 0; step < lines.size(); step++) {
                    int index = latest ? lines.size() - 1 - step : step;
                    if (latest && index <= newestLine) {
                        break;
                    }
                    Matcher found = pattern.matcher(lines.get(index));
                    if (found.find()) {
                        newest = toProblem(rule, found, lines.get(index), lines, secrets);
                        newestLine = index;
                        if (!latest) {
                            return Optional.of(newest);
                        }
                        break;
                    }
                }
            }
        }
        return Optional.ofNullable(newest);
    }

    private static Problem toProblem(Rule rule, Matcher found, String line, List<String> lines, Collection<String> secrets) {
        List<String> values = new ArrayList<>();
        for (int group = 1; group <= found.groupCount(); group++) {
            if (found.group(group) != null) {
                values.add(shorten(hide(found.group(group), secrets), 120));
            }
        }
        RuleText text = rule.text();
        String evidence = "";
        if ("error".equals(text.evidence())) {
            evidence = lastError(lines, secrets);
        }
        if (evidence.isEmpty() && (rule.hide() == null || !rule.hide().matcher(line).find())) {
            evidence = shorten(hide(line.trim(), secrets), MAX_EVIDENCE);
        }
        return new Problem(text.id(), text.title(), values, text.steps(), text.owner(), text.action(), evidence);
    }

    private static String lastError(List<String> lines, Collection<String> secrets) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i);
            if (ERROR_LINE.matcher(line).find() && !EMPTY_TALK.matcher(line).find()) {
                return shorten(hide(line.trim(), secrets), MAX_EVIDENCE);
            }
        }
        return "";
    }

    /** The lines that really happened, without what Jenkins and Docker add. */
    private static List<String> clean(String log) {
        if (log == null) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String raw : log.split("\\R")) {
            String line = COLORS.matcher(raw.length() > MAX_LINE ? raw.substring(0, MAX_LINE) : raw).replaceAll("");
            String withoutTime = line.replaceFirst("^\\[\\d{4}-\\d\\d-\\d\\dT[\\d:.]+Z] ?", "");
            if (!REPEATED_COMMAND.matcher(withoutTime).find()) {
                String text = PREFIX.matcher(line).replaceFirst("");
                if (!text.isBlank() && !REPEATED_COMMAND.matcher(text).find()) {
                    lines.add(text);
                }
            }
        }
        return lines;
    }

    static String hide(String text, Collection<String> secrets) {
        String hidden = text;
        for (String secret : secrets) {
            if (secret != null && secret.length() >= 4) {
                hidden = hidden.replace(secret, "***");
            }
        }
        for (Pattern secret : SECRETS) {
            hidden = secret.matcher(hidden).replaceAll("$1***");
        }
        return hidden;
    }

    private static String shorten(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
