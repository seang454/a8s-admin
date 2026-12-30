package co.istad.backup.service;

import lombok.Getter;

/** The message is for the user. */
@Getter
public class BackupException extends RuntimeException {

    public enum Reason { INVALID, FORBIDDEN, NOT_FOUND, CONFLICT, UNAVAILABLE }

    private final Reason reason;

    public BackupException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }
}
