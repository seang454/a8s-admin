package co.istad.dbaas.application.service.console;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static co.istad.dbaas.application.service.console.Shell.quote;

final class PostgresConsole implements ConsoleEngine {

    private static final String NULL = "\u2400a8s";
    private static final String NEXT = "a8s-next-table";
    /** e.g. "UPDATE 3" or "CREATE TABLE" */
    private static final Pattern DONE = Pattern.compile("([A-Z]{2,}(?: [A-Z]+)*)(?: 0)?(?: (\\d+))?");

    private static String psql(Login login, String... statements) {
        // In a cluster only the administrator may use the local socket, and only shared memory can be written to.
        StringBuilder command = new StringBuilder("psql -X --csv -P null=" + quote(NULL) + " -v ON_ERROR_STOP=1 -v FETCH_COUNT=500 "
                + (login.cluster() ? "-h 127.0.0.1 " : "") + "-U "
                + quote(login.username()) + " -d " + quote(login.database()));
        for (String statement : statements) {
            command.append(" -c ").append(quote(statement));
        }
        return Shell.run((login.cluster() ? "export TMPDIR=/dev/shm\n" : "") + "export PGPASSWORD=" + quote(login.password()) + " PGOPTIONS='-c statement_timeout=20s' PGCLIENTENCODING=UTF8",
                command.toString());
    }

    private static String literal(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static String name(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    /** Quoted fields may hold commas, quotes and line breaks. A last line that was cut off is left out. */
    static List<List<String>> parse(String csv) {
        List<List<String>> lines = new ArrayList<>();
        List<String> line = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        String text = csv.endsWith("\n") ? csv : csv + "\n";
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c != '"') {
                    field.append(c);
                } else if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',' || c == '\n') {
                line.add(field.toString());
                field.setLength(0);
                if (c == '\n') {
                    lines.add(line);
                    line = new ArrayList<>();
                }
            } else {
                field.append(c);
            }
        }
        return lines;
    }

    private static List<Object> values(List<String> line) {
        return new ArrayList<>(line.stream().map(value -> NULL.equals(value) ? null : (Object) value).toList());
    }

    private static Grid grid(List<List<String>> lines, Map<String, String> types) {
        return lines.isEmpty() ? Grid.EMPTY : Grid.of(lines.getFirst(), lines.stream().skip(1)
                .filter(line -> line.size() == lines.getFirst().size()).map(PostgresConsole::values).toList(), types);
    }

    @Override public String container() { return "postgresql"; }
    @Override public String clusterContainer(String releaseName) { return "postgres"; }

    /** Only the main server accepts changes. */
    @Override
    public boolean isClusterServer(Map<String, Object> pod) {
        return pod.get("labels") instanceof Map<?, ?> labels && ("primary".equals(labels.get("cnpg.io/instanceRole")) || "primary".equals(labels.get("role")));
    }

    @Override public String namespacesLabel() { return "Schemas"; }
    @Override public String objectsLabel() { return "Tables"; }

    @Override public String version(Login login) { return psql(login, "SHOW server_version"); }

    @Override public String readVersion(String output) { return parse(output).getLast().getFirst(); }

    @Override
    public String namespaces(Login login) {
        return psql(login, "SELECT nspname FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname <> 'information_schema' "
                + "ORDER BY nspname <> 'public', nspname");
    }

    @Override
    public List<Item> readNamespaces(Login login, String output) {
        return parse(output).stream().skip(1).map(line -> new Item(line.getFirst(), line.getFirst(), "schema", null, null)).toList();
    }

    @Override
    public String objects(Login login, String namespace) {
        return psql(login, "SELECT relname, CASE WHEN relkind IN ('v','m') THEN 'view' ELSE 'table' END FROM pg_class "
                + "WHERE relnamespace = " + literal(name(namespace)) + "::regnamespace AND relkind IN ('r','p','v','m','f') ORDER BY 1 LIMIT 1000");
    }

    @Override
    public List<Item> readObjects(String namespace, String output) {
        return parse(output).stream().skip(1).filter(line -> line.size() == 2)
                .map(line -> new Item(line.get(0), line.get(0), line.get(1), namespace, null)).toList();
    }

    @Override
    public String data(Login login, String namespace, String object, int offset, int count) {
        String table = name(namespace) + "." + name(object);
        return psql(login,
                "SELECT attname, format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid = " + literal(table)
                        + "::regclass AND attnum > 0 AND NOT attisdropped ORDER BY attnum",
                "SELECT '" + NEXT + "'",
                "SELECT * FROM " + table + " LIMIT " + count + " OFFSET " + offset);
    }

    @Override
    public Grid readData(String output) {
        List<List<String>> lines = parse(output);
        int next = lines.indexOf(List.of(NEXT));
        if (next < 1) {
            return Grid.EMPTY;
        }
        Map<String, String> types = new LinkedHashMap<>();
        lines.subList(1, next - 1).forEach(line -> types.put(line.get(0), line.get(1)));
        return grid(lines.subList(next + 1, lines.size()), types);
    }

    @Override
    public String query(Login login, String statement) {
        // psql runs everything that starts so by itself, even programs
        if (statement.strip().startsWith("\\")) {
            throw new IllegalArgumentException("Commands with a backslash work only in psql. Write SQL here.");
        }
        return psql(login, statement);
    }

    @Override
    public Answer readAnswer(String output) {
        List<List<String>> lines = parse(output.isEmpty() ? "" : output);
        List<String> last = lines.getLast();
        var done = DONE.matcher(last.size() == 1 ? last.getFirst() : "");
        if (!done.matches()) {
            return new Answer(grid(lines, Map.of()), null, null);
        }
        Integer affected = done.group(2) == null ? null : Integer.valueOf(done.group(2));
        // INSERT ... RETURNING gives rows and then says how many
        List<List<String>> before = lines.subList(0, lines.size() - 1);
        return before.isEmpty() ? new Answer(null, affected, last.getFirst()) : new Answer(grid(before, Map.of()), affected, last.getFirst());
    }
}
