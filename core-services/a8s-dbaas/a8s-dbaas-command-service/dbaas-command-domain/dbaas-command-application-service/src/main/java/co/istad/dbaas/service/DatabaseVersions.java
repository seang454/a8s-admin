package co.istad.dbaas.service;

import java.util.List;
import java.util.Map;

/**
 * Newest first, as in the frontend (database-engine-catalog.ts). SQL Server is missing on purpose: 2022 did not start with
 * the files of 2019 when it was tried.
 */
final class DatabaseVersions {

    private static final Map<String, List<String>> OFFERED = Map.of(
            "MONGODB", List.of("8.0", "7.0"),
            "MYSQL", List.of("8.4", "8.0"),
            "REDIS", List.of("8.0", "7.2"),
            "CASSANDRA", List.of("5.0.5", "4.1.3"));

    private DatabaseVersions() {}

    /** No database can read the files of a newer version, and PostgreSQL not even those of an older one. */
    static void requireUpgrade(String engine, String current, String wanted) {
        List<String> offered = OFFERED.getOrDefault(engine, List.of());
        int from = offered.indexOf(current);
        int to = offered.indexOf(wanted);
        if (from < 0 || to < 0 || to >= from) {
            throw new IllegalArgumentException("This database cannot be changed to that version. Only a newer version that keeps its data is possible.");
        }
    }
}
