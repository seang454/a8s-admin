package co.istad.dbaas.domain.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum ResourceProfile {
    DEV_SHARED,
    SMALL_1C_2G,
    MEDIUM_2C_4G,
    LARGE_4C_8G,
    XLARGE_8C_16G;

    @JsonCreator
    public static ResourceProfile fromValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase().replace('-', '_');
        return switch (normalized) {
            case "DEV", "DEV_SHARED", "FREE" -> DEV_SHARED;
            case "SMALL", "SMALL_1C_2G" -> SMALL_1C_2G;
            case "MEDIUM", "MEDIUM_2C_4G" -> MEDIUM_2C_4G;
            case "LARGE", "LARGE_4C_8G" -> LARGE_4C_8G;
            case "XLARGE", "XLARGE_8C_16G" -> XLARGE_8C_16G;
            default -> ResourceProfile.valueOf(normalized);
        };
    }
}
