package co.istad.dbaas.application.service.console;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static co.istad.dbaas.application.service.console.Shell.quote;

final class MySqlConsole implements ConsoleEngine {

    private static final String AFFECTED = "a8s_affected";
    private static final Pattern ROW = Pattern.compile("<row>(.*?)</row>", Pattern.DOTALL);
    private static final Pattern FIELD = Pattern.compile("<field name=\"([^\"]*)\"(?: xsi:nil=\"true\" />|>(.*?)</field>)", Pattern.DOTALL);

    private static String mysql(Login login, String statements) {
        String prepare = "export MYSQL_PWD=" + quote(login.password());
        if (login.cluster()) {
            // The operator starts a cluster without the database its owner asked for.
            prepare += "\nmysql --protocol=tcp -h127.0.0.1 -u " + quote(login.username()) + " -e "
                    + quote("CREATE DATABASE IF NOT EXISTS " + name(login.database())) + " >/dev/null 2>&1 || true";
        }
        return Shell.run(prepare,
                "mysql --xml --quick --default-character-set=utf8mb4 --protocol=tcp -h127.0.0.1 -u " + quote(login.username())
                        + " -e " + quote("SET SESSION max_execution_time=20000; " + statements) + " " + quote(login.database()));
    }

    private static String literal(String value) {
        return "CONVERT(X'" + HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8)) + "' USING utf8mb4)";
    }

    private static String name(String value) {
        return "`" + value.replace("`", "``") + "`";
    }

    /** One table per statement that gave rows. XML is the only form in which this client tells NULL from the text "NULL". */
    static List<Grid> parse(String xml, Map<String, String> types) {
        List<Grid> grids = new ArrayList<>();
        for (String table : xml.split("<resultset ")) {
            List<String> labels = new ArrayList<>();
            List<List<Object>> rows = new ArrayList<>();
            Matcher row = ROW.matcher(table);
            while (row.find()) {
                List<Object> values = new ArrayList<>();
                Matcher field = FIELD.matcher(row.group(1));
                while (field.find()) {
                    if (rows.isEmpty()) {
                        labels.add(unescape(field.group(1)));
                    }
                    values.add(field.group(2) == null ? null : unescape(field.group(2)));
                }
                rows.add(values);
            }
            if (!rows.isEmpty()) {
                grids.add(Grid.of(labels, rows, types));
            }
        }
        return grids;
    }

    private static String unescape(String text) {
        return text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&");
    }

    private static List<List<String>> strings(String output) {
        List<Grid> grids = parse(output, Map.of());
        return grids.isEmpty() ? List.of() : grids.getFirst().rows().stream()
                .map(row -> row.values().stream().map(value -> value == null ? "" : value.toString()).toList()).toList();
    }

    @Override public String container() { return "mysql"; }
    @Override public String clusterContainer(String releaseName) { return "pxc"; }
    /** Every server accepts changes; the others are proxies. */
    @Override public boolean isClusterServer(Map<String, Object> pod) { return String.valueOf(pod.get("name")).contains("-mysql-pxc-"); }
    @Override public String namespacesLabel() { return "Databases"; }
    @Override public String objectsLabel() { return "Tables"; }

    @Override public String version(Login login) { return mysql(login, "SELECT VERSION()"); }

    @Override public String readVersion(String output) { return strings(output).getFirst().getFirst(); }

    @Override
    public String namespaces(Login login) {
        return mysql(login, "SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT IN "
                + "('information_schema','performance_schema','mysql','sys') ORDER BY schema_name <> DATABASE(), schema_name");
    }

    @Override
    public List<Item> readNamespaces(Login login, String output) {
        return strings(output).stream().map(line -> new Item(line.getFirst(), line.getFirst(), "database", null, null)).toList();
    }

    @Override
    public String objects(Login login, String namespace) {
        return mysql(login, "SELECT table_name, IF(table_type LIKE '%VIEW', 'view', 'table') FROM information_schema.tables WHERE table_schema = "
                + literal(namespace) + " ORDER BY 1 LIMIT 1000");
    }

    @Override
    public List<Item> readObjects(String namespace, String output) {
        return strings(output).stream().map(line -> new Item(line.get(0), line.get(0), line.get(1), namespace, null)).toList();
    }

    @Override
    public String data(Login login, String namespace, String object, int offset, int count) {
        return mysql(login, "SELECT column_name, column_type FROM information_schema.columns WHERE table_schema = " + literal(namespace)
                + " AND table_name = " + literal(object) + " ORDER BY ordinal_position; "
                + "SELECT * FROM " + name(namespace) + "." + name(object) + " LIMIT " + count + " OFFSET " + offset);
    }

    @Override
    public Grid readData(String output) {
        List<Grid> grids = parse(output, Map.of());
        if (grids.isEmpty()) {
            return Grid.EMPTY;
        }
        Map<String, String> types = new LinkedHashMap<>();
        grids.getFirst().rows().forEach(row -> {
            List<Object> values = List.copyOf(row.values());
            types.put(values.get(0).toString(), values.get(1).toString());
        });
        // without rows the client does not even name the columns
        return grids.size() < 2 ? Grid.of(List.copyOf(types.keySet()), List.of(), types) : parse(output, types).get(1);
    }

    /** The server prepares the statement, so the client never looks for commands of its own in it, such as "system". */
    @Override
    public String query(Login login, String statement) {
        String one = statement.strip().replaceAll(";+$", "");
        return mysql(login, "SET @a8s = " + literal(one) + "; PREPARE a8s FROM @a8s; EXECUTE a8s; SELECT ROW_COUNT() AS " + AFFECTED);
    }

    @Override
    public Answer readAnswer(String output) {
        List<Grid> grids = parse(output, Map.of());
        Grid last = grids.isEmpty() ? null : grids.getLast();
        boolean complete = last != null && last.columns().size() == 1 && last.columns().getFirst().label().equals(AFFECTED);
        if (grids.size() > 1 || !complete) {
            return new Answer(grids.isEmpty() ? Grid.EMPTY : grids.getFirst(), null, null);
        }
        int affected = Integer.parseInt(String.valueOf(last.rows().getFirst().get(AFFECTED)));
        // -1: it was a question that found nothing
        return affected < 0 ? new Answer(Grid.EMPTY, null, "No rows.") : new Answer(null, affected, "Done.");
    }
}
