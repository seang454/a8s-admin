package co.istad.dbaas.application.service.console;

import co.istad.dbaas.application.service.DatabaseCommandException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static co.istad.dbaas.application.service.console.Shell.quote;

final class RedisConsole implements ConsoleEngine {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** The names and types of some keys; KEYS would stop a large database. */
    private static final String KEYS = """
            local found, cursor = {}, '0'
            repeat
              local page = redis.call('SCAN', cursor, 'COUNT', 500)
              cursor = page[1]
              for _, key in ipairs(page[2]) do found[#found + 1] = {key, redis.call('TYPE', key).ok} end
            until cursor == '0' or #found >= 1000
            return found""";
    /** Whatever a key holds, as rows of text; the first row names the columns. */
    private static final String VALUES = """
            local key, from, count = KEYS[1], tonumber(ARGV[1]), tonumber(ARGV[2])
            local kind = redis.call('TYPE', key).ok
            local rows = {}
            if kind == 'string' then
              rows = {{'value'}}
              if from == 0 then rows[2] = {redis.call('GET', key)} end
            elseif kind == 'list' then
              rows = {{'index', 'value'}}
              for i, value in ipairs(redis.call('LRANGE', key, from, from + count - 1)) do rows[#rows + 1] = {tostring(from + i - 1), value} end
            elseif kind == 'zset' then
              rows = {{'member', 'score'}}
              local all = redis.call('ZRANGE', key, from, from + count - 1, 'WITHSCORES')
              for i = 1, #all, 2 do rows[#rows + 1] = {all[i], all[i + 1]} end
            elseif kind == 'hash' then
              rows = {{'field', 'value'}}
              local all = redis.call('HKEYS', key)
              for i = from + 1, math.min(#all, from + count) do rows[#rows + 1] = {all[i], redis.call('HGET', key, all[i])} end
            elseif kind == 'set' then
              rows = {{'member'}}
              local all = redis.call('SMEMBERS', key)
              table.sort(all)
              for i = from + 1, math.min(#all, from + count) do rows[#rows + 1] = {all[i]} end
            else
              rows = {{'type'}, {kind}}
            end
            return rows""";

    private static String redis(Login login, String before, String arguments) {
        return Shell.run("export REDISCLI_AUTH=" + quote(login.password()),
                // -c goes on to the server that holds the key
                before + "redis-cli " + (login.cluster() ? "-c " : "") + "-e --json --no-auth-warning --user " + quote(login.username()) + " -n " + Integer.parseInt(login.database())
                        + " " + arguments);
    }

    private static JsonNode read(String output) {
        try {
            return output.isBlank() ? JSON.nullNode() : JSON.readTree(output);
        } catch (JsonProcessingException ex) {
            return JSON.getNodeFactory().textNode(output);
        }
    }

    private static Object plain(JsonNode value) {
        return value.isNull() ? null : value.isValueNode() ? value.asText() : value.toString();
    }

    @Override public String container() { return "redis"; }
    @Override public String clusterContainer(String releaseName) { return releaseName + "-redis-leader"; }
    @Override public boolean isClusterServer(Map<String, Object> pod) { return String.valueOf(pod.get("name")).contains("-redis-leader-"); }
    @Override public boolean isDataSpread() { return true; }
    @Override public String namespacesLabel() { return "Databases"; }
    @Override public String objectsLabel() { return "Keys"; }

    @Override public String version(Login login) { return redis(login, "", "INFO server"); }

    @Override
    public String readVersion(String output) {
        return read(output).asText().replaceAll("(?s).*redis_version:([^\\s]+).*", "$1");
    }

    @Override public String namespaces(Login login) { return redis(login, "", "PING"); }

    @Override
    public List<Item> readNamespaces(Login login, String output) {
        return List.of(new Item(login.database(), login.database(), "database", null, null));
    }

    @Override public String objects(Login login, String namespace) { return redis(login, "", "EVAL_RO " + quote(KEYS) + " 0"); }

    @Override
    public List<Item> readObjects(String namespace, String output) {
        List<Item> items = new ArrayList<>();
        read(output).forEach(pair -> items.add(new Item(pair.path(0).asText(), pair.path(0).asText(), "key", namespace, pair.path(1).asText())));
        items.sort(java.util.Comparator.comparing(Item::label));
        return items;
    }

    @Override
    public String data(Login login, String namespace, String object, int offset, int count) {
        return redis(login, "", "EVAL_RO " + quote(VALUES) + " 1 " + quote(object) + " " + offset + " " + count);
    }

    @Override
    public Grid readData(String output) {
        List<String> labels = new ArrayList<>();
        List<List<Object>> rows = new ArrayList<>();
        for (JsonNode line : read(output)) {
            if (labels.isEmpty()) {
                line.forEach(label -> labels.add(label.asText()));
            } else {
                List<Object> row = new ArrayList<>();
                line.forEach(value -> row.add(plain(value)));
                rows.add(row);
            }
        }
        return Grid.of(labels, rows, Map.of());
    }

    /** The client itself splits the line into words, as people know it from the terminal. */
    @Override
    public String query(Login login, String statement) {
        if (statement.strip().contains("\n")) {
            throw new IllegalArgumentException("Run one Redis command at a time.");
        }
        return redis(login, "printf '%s\\n' " + quote(statement.strip().replaceAll(";+$", "")) + " | ", "");
    }

    @Override
    public Answer readAnswer(String said) {
        // In a cluster the client first tells which server it goes on to.
        String output = said.replaceFirst("\\A(-> Redirected to slot \\[\\d+] located at \\S+\\R?)+", "");
        if (output.startsWith("error:")) {
            throw new DatabaseCommandException(read(output.substring("error:".length())).asText());
        }
        JsonNode answer = read(output);
        if (!answer.isContainerNode()) {
            return new Answer(null, null, answer.isNull() ? "(nil)" : answer.asText());
        }
        List<List<Object>> rows = new ArrayList<>();
        if (answer.isObject()) {
            answer.fields().forEachRemaining(field -> rows.add(new ArrayList<>(java.util.Arrays.asList(field.getKey(), plain(field.getValue())))));
            return new Answer(Grid.of(List.of("field", "value"), rows, Map.of()), null, null);
        }
        answer.forEach(value -> rows.add(new ArrayList<>(java.util.Collections.singletonList(plain(value)))));
        return new Answer(Grid.of(List.of("value"), rows, Map.of()), null, null);
    }
}
