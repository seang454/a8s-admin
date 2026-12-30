package co.istad.dbaas.application.service.console;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static co.istad.dbaas.application.service.console.Shell.quote;

final class MongoConsole implements ConsoleEngine {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern MESSAGE = Pattern.compile("\"message\": \"((?:[^\"\\\\]|\\\\.)*)\"");
    /** A search gives a cursor, which the shell cannot write as JSON, and which is used up once the shell has shown it. */
    private static final String TAKE = "(a8s !== null && typeof a8s === 'object' && typeof a8s.hasNext === 'function') "
            + "? (() => { const found = []; while (found.length <= 1000 && a8s.hasNext()) found.push(a8s.next()); return found; })() : a8s";

    private static String mongosh(Login login, String script) {
        return Shell.run("", command(login) + " --eval " + quote(script));
    }

    private static String command(Login login) {
        if (login.cluster()) {
            // With the name of the replica set the client itself goes on to the server that accepts changes.
            return "mongosh " + quote("mongodb://localhost:27017/" + URLEncoder.encode(login.database(), StandardCharsets.UTF_8)
                    + "?replicaSet=rs0&authSource=admin&serverSelectionTimeoutMS=10000")
                    + " --quiet --norc --json=relaxed -u " + quote(login.username()) + " -p " + quote(login.password());
        }
        return "mongosh --quiet --norc --json=relaxed -u " + quote(login.username()) + " -p " + quote(login.password())
                + " --authenticationDatabase " + quote(login.database()) + " " + quote(login.database());
    }

    private static String text(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static JsonNode read(String output) {
        try {
            return output.isBlank() ? JSON.nullNode() : JSON.readTree(output);
        } catch (JsonProcessingException ex) {
            // what print() wrote, or an answer that was cut off
            return JSON.getNodeFactory().textNode(output);
        }
    }

    /** Values that are documents themselves are shown as text. */
    private static Object plain(JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        if (value.isObject() && value.size() == 1 && value.fieldNames().next().matches("\\$(oid|date|numberDecimal|numberLong|uuid)")) {
            JsonNode inner = value.elements().next();
            return inner.isValueNode() ? inner.asText() : inner.toString();
        }
        return value.isContainerNode() ? value.toString() : value.isTextual() ? value.asText() : JSON.convertValue(value, Object.class);
    }

    private static Map<String, Object> document(JsonNode node) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (node.isObject()) {
            node.fields().forEachRemaining(field -> row.put(field.getKey(), plain(field.getValue())));
        } else {
            row.put("value", plain(node));
        }
        return row;
    }

    private static Grid grid(JsonNode documents) {
        List<Map<String, Object>> rows = new ArrayList<>();
        documents.forEach(node -> rows.add(document(node)));
        return Grid.ofDocuments(rows);
    }

    @Override public String container() { return "mongodb"; }
    @Override public String clusterContainer(String releaseName) { return "mongod"; }
    @Override public boolean isClusterServer(Map<String, Object> pod) { return String.valueOf(pod.get("name")).contains("-mongodb-rs0-"); }
    @Override public String namespacesLabel() { return "Databases"; }
    @Override public String objectsLabel() { return "Collections"; }

    @Override public String version(Login login) { return mongosh(login, "db.version()"); }

    @Override public String readVersion(String output) { return read(output).asText(); }

    /** The user of the application can only see its own database. */
    @Override public String namespaces(Login login) { return mongosh(login, "db.getName()"); }

    @Override
    public List<Item> readNamespaces(Login login, String output) {
        return List.of(new Item(login.database(), login.database(), "database", null, null));
    }

    @Override
    public String objects(Login login, String namespace) {
        return mongosh(login, "db.getCollectionInfos({}, {nameOnly: true}).filter(c => !c.name.startsWith('system.') && c.name !== '_a8s_init')"
                + ".map(c => [c.name, c.type]).sort()");
    }

    @Override
    public List<Item> readObjects(String namespace, String output) {
        List<Item> items = new ArrayList<>();
        read(output).forEach(pair -> items.add(new Item(pair.path(0).asText(), pair.path(0).asText(),
                "view".equals(pair.path(1).asText()) ? "view" : "collection", namespace, null)));
        return items;
    }

    @Override
    public String data(Login login, String namespace, String object, int offset, int count) {
        return mongosh(login, "db.getCollection(" + text(object) + ").find().maxTimeMS(20000).skip(" + offset + ").limit(" + count + ").toArray()");
    }

    @Override public Grid readData(String output) { return grid(read(output)); }

    /** Several statements are no expression. The shell notices that before it runs anything, so they are then run as they are. */
    @Override
    public String query(Login login, String statement) {
        String one = statement.strip().replaceAll(";+$", "");
        return Shell.run("answer() { " + command(login) + " --eval " + quote("a8s = (" + one + "\n);\n0") + " --eval " + quote(TAKE) + "; }\n"
                        + "plain() { " + command(login) + " --eval " + quote(statement) + "; }",
                "{ answer > \"$d/first\" 2>&1; result=$?; if [ $result != 0 ] && grep -q BABEL_PARSE_ERROR \"$d/first\"; then plain; "
                        + "elif [ $result != 0 ]; then cat \"$d/first\" >&2; (exit $result); else cat \"$d/first\"; fi; }");
    }

    @Override
    public String readError(String output) {
        Matcher found = MESSAGE.matcher(output);
        return found.find() ? read("\"" + found.group(1) + "\"").asText() : output;
    }

    @Override
    public Answer readAnswer(String output) {
        JsonNode answer = read(output);
        if (answer.path("type").asText().matches("Show\\w+Result")) {
            answer = answer.path("value");
        }
        if (answer.isArray()) {
            return new Answer(grid(answer), null, null);
        }
        if (answer.isObject()) {
            return new Answer(Grid.ofDocuments(List.of(document(answer))), null, null);
        }
        return new Answer(null, null, answer.isNull() ? "Done." : answer.asText());
    }
}
