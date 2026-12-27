package co.istad.dbaas.domain.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum DatabaseTopology {
    STANDALONE,
    PRIMARY_REPLICA,
    HA_CLUSTER;

    @JsonCreator
    public static DatabaseTopology fromValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase().replace('-', '_');
        return switch (normalized) {
            case "SINGLE", "STANDALONE" -> STANDALONE;
            case "PRIMARY_REPLICA", "REPLICA" -> PRIMARY_REPLICA;
            case "CLUSTER", "HA", "HA_CLUSTER" -> HA_CLUSTER;
            default -> DatabaseTopology.valueOf(normalized);
        };
    }
}
