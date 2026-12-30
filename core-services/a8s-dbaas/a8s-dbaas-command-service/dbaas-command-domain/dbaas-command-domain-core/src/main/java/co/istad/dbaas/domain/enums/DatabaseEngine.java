package co.istad.dbaas.domain.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum DatabaseEngine {
    POSTGRESQL,
    MYSQL,
    MONGODB,
    REDIS,
    CASSANDRA,
    SQLSERVER,
    ORACLE;

    @JsonCreator
    public static DatabaseEngine fromValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase();
        return switch (normalized) {
            case "POSTGRES", "POSTGRESQL", "PG" -> POSTGRESQL;
            case "MYSQL", "MARIADB" -> MYSQL;
            case "MONGO", "MONGODB" -> MONGODB;
            case "REDIS" -> REDIS;
            case "CASSANDRA" -> CASSANDRA;
            case "SQLSERVER", "SQL_SERVER", "SQL-SERVER", "MSSQL" -> SQLSERVER;
            case "ORACLE" -> ORACLE;
            default -> DatabaseEngine.valueOf(normalized);
        };
    }
}
