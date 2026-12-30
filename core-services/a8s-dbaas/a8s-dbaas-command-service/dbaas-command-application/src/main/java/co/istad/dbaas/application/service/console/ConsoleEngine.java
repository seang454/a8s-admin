package co.istad.dbaas.application.service.console;

import java.util.List;
import java.util.Map;

/** What one type of database needs, so that people can look into it. The scripts run in the pod of the database. */
interface ConsoleEngine {

    /** @param type as the website knows it: schema, database, table, view, collection or key */
    record Item(String id, String label, String type, String namespace, String subtitle) {}

    /** @param grid null when the statement gives no table */
    record Answer(Grid grid, Integer affectedRows, String message) {}

    /** Who asks, and where. */
    record Login(String username, String password, String database, boolean cluster) {}

    String container();

    /** The container of a server when an operator runs the database as a cluster. */
    String clusterContainer(String releaseName);

    /** Whether this pod of a cluster is a server that can answer and accept changes, or knows who does. */
    boolean isClusterServer(Map<String, Object> pod);

    /** Whether each server of a cluster holds only a part of the data. */
    default boolean isDataSpread() {
        return false;
    }

    String namespacesLabel();

    String objectsLabel();

    String version(Login login);

    String readVersion(String output);

    String namespaces(Login login);

    List<Item> readNamespaces(Login login, String output);

    String objects(Login login, String namespace);

    List<Item> readObjects(String namespace, String output);

    /** One row more than asked for shows that there are more. */
    String data(Login login, String namespace, String object, int offset, int count);

    Grid readData(String output);

    String query(Login login, String statement);

    Answer readAnswer(String output);

    /** What went wrong, for people. */
    default String readError(String output) {
        return output;
    }
}
