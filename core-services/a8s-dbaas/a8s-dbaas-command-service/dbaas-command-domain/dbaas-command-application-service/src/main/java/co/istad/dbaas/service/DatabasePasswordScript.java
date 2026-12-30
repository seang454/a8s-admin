package co.istad.dbaas.service;

/**
 * Shell scripts that change the password of the application user of a single database. They run in its container, where
 * the administrator's password already is.
 */
final class DatabasePasswordScript {

    private DatabasePasswordScript() {}

    /** The name of the container in the chart. */
    static String containerOf(String engine) {
        return switch (engine) {
            case "POSTGRESQL" -> "postgresql";
            case "MYSQL" -> "mysql";
            case "MONGODB" -> "mongodb";
            case "REDIS" -> "redis";
            case "CASSANDRA" -> "cassandra";
            case "SQLSERVER" -> "sqlserver";
            case "ORACLE" -> "oracle";
            default -> throw new IllegalArgumentException("Unsupported database engine: " + engine);
        };
    }

    /** @param from the password that is probably valid now; the script also works when {@code to} already is */
    static String of(String engine, String username, String databaseName, String from, String to) {
        return "set -eu\n" + switch (engine) {
            case "POSTGRESQL" -> "psql -q -v ON_ERROR_STOP=1 -U " + shell(username) + " -d " + shell(databaseName) + " -c "
                    + shell("ALTER ROLE \"" + username.replace("\"", "\"\"") + "\" WITH PASSWORD " + sql(to));
            case "MYSQL" -> "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot -e "
                    // a backslash starts an escape in MySQL
                    + shell("ALTER USER " + sql(username.replace("\\", "\\\\")) + "@'%' IDENTIFIED BY " + sql(to.replace("\\", "\\\\")));
            case "MONGODB" -> "export NEW_PASSWORD=" + shell(to) + "\n"
                    + "mongosh --quiet -u \"$MONGO_INITDB_ROOT_USERNAME\" -p \"$MONGO_INITDB_ROOT_PASSWORD\" --authenticationDatabase admin --eval "
                    + shell("db.getSiblingDB(process.env.APP_DATABASE).changeUserPassword(process.env.APP_USERNAME, process.env.NEW_PASSWORD)");
            // redis-cli reports a refused command as text, not as a failure. Its user changes itself, so the old password is needed.
            case "REDIS" -> "for current in " + shell(from) + " " + shell(to) + "; do\n"
                    + "  answer=$(REDISCLI_AUTH=\"$current\" redis-cli --user " + shell(username) + " --no-auth-warning ACL SETUSER "
                    + shell(username) + " resetpass " + shell(">" + to) + " 2>&1) || true\n"
                    + "  [ \"$answer\" = OK ] && exit 0\n"
                    + "done\necho \"$answer\" >&2; exit 1";
            case "CASSANDRA" -> "cqlsh 127.0.0.1 -u cassandra -p \"$CASSANDRA_SUPERUSER_PASSWORD\" -e "
                    + shell("ALTER ROLE " + username + " WITH PASSWORD = " + sql(to));
            case "SQLSERVER" -> "for tool in /opt/mssql-tools18/bin/sqlcmd /opt/mssql-tools/bin/sqlcmd; do [ -x \"$tool\" ] && break; done\n"
                    // -b: fail when the change fails; -x: a password may contain $(...)
                    + "\"$tool\" -b -x -C -S localhost -U sa -P \"$MSSQL_SA_PASSWORD\" -Q "
                    + shell("ALTER LOGIN [" + username + "] WITH PASSWORD = N" + sql(to));
            // Letters, numbers and _ only, see requireValidLogin; the image writes them in upper case.
            case "ORACLE" -> "sqlplus -s / as sysdba <<'A8S'\n"
                    + "WHENEVER SQLERROR EXIT FAILURE\nSET DEFINE OFF\n"
                    + "ALTER SESSION SET CONTAINER = " + databaseName + ";\n"
                    + "ALTER USER " + username + " IDENTIFIED BY \"" + to + "\" ACCOUNT UNLOCK;\n"
                    // The image creates the user in its own database as well, where the old password would go on working.
                    + "ALTER SESSION SET CONTAINER = FREEPDB1;\n"
                    + "BEGIN EXECUTE IMMEDIATE 'ALTER USER " + username + " IDENTIFIED BY \"" + to + "\"';\n"
                    + "EXCEPTION WHEN OTHERS THEN IF SQLCODE != -1918 THEN RAISE; END IF; END;\n/\nA8S";
            default -> throw new IllegalArgumentException("Unsupported database engine: " + engine);
        };
    }

    private static String shell(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String sql(String value) {
        return "'" + value.replace("'", "''") + "'";
    }
}
