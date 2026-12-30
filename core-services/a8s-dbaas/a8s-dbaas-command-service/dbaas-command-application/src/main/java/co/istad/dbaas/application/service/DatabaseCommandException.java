package co.istad.dbaas.application.service;

/** The message is for the user. */
public class DatabaseCommandException extends RuntimeException {

    public DatabaseCommandException(String message) {
        super(message);
    }
}
