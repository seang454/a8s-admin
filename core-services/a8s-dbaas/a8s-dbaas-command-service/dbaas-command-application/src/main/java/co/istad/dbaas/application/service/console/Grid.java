package co.istad.dbaas.application.service.console;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A table for the screen. */
public record Grid(List<Column> columns, List<Map<String, Object>> rows) {

    static final Grid EMPTY = new Grid(List.of(), List.of());

    public record Column(String id, String label, String type) {}

    /** Two columns can have the same name, so each gets an id of its own. */
    static Grid of(List<String> labels, List<List<Object>> values, Map<String, String> types) {
        List<Column> columns = new ArrayList<>();
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (String label : labels) {
            int count = seen.merge(label, 1, Integer::sum);
            columns.add(new Column(count == 1 ? label : label + "#" + count, label, types.getOrDefault(label, "text")));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (List<Object> line : values) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < columns.size() && i < line.size(); i++) {
                row.put(columns.get(i).id(), line.get(i));
            }
            rows.add(row);
        }
        return new Grid(columns, rows);
    }

    /** Documents may each have other fields. */
    static Grid ofDocuments(List<Map<String, Object>> documents) {
        Map<String, Integer> labels = new LinkedHashMap<>();
        documents.forEach(document -> document.keySet().forEach(key -> labels.putIfAbsent(key, labels.size())));
        return of(List.copyOf(labels.keySet()), documents.stream()
                .map(document -> labels.keySet().stream().map(document::get).toList())
                .map(line -> (List<Object>) new ArrayList<Object>(line)).toList(), Map.of());
    }

    Grid firstRows(int count) {
        return rows.size() <= count ? this : new Grid(columns, rows.subList(0, count));
    }
}
