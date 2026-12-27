package co.istad.dbaas.service;

public class DatabaseAlreadyExistsException extends RuntimeException {
    public DatabaseAlreadyExistsException(String namespace, String releaseName) {
        super("A database named '" + releaseName + "' already exists in " + namespace
                + ". Choose another name, or delete the existing one first.");
    }
}
