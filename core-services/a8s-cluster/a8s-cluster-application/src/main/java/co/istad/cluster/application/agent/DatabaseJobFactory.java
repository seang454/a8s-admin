package co.istad.cluster.application.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * The Kubernetes job that saves a single database to the storage of A8S, or brings it back. It runs next to the database
 * with the same image, so its tools always fit, and with the same settings, so no password is copied. The storage is only
 * known to it as a link for one file, which stops working after some hours.
 */
final class DatabaseJobFactory {

    enum Action { BACKUP, RESTORE }

    /** @param reachable succeeds as soon as the database answers */
    private record Scripts(String reachable, String backup, String restore) {}

    private static final int MAX_SECONDS = 3 * 60 * 60;
    private static final String CURL_IMAGE = "curlimages/curl:8.11.1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Map<String, Scripts> SCRIPTS = Map.of(
            "a8s-postgresql", new Scripts("pg_isready -q -h \"$A8S_HOST\"", """
                    export PGPASSWORD="$POSTGRES_PASSWORD"
                    pg_dump -h "$A8S_HOST" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc -f /backup/dump""", """
                    export PGPASSWORD="$POSTGRES_PASSWORD" PGOPTIONS="-c lock_timeout=60s"
                    # in one transaction: when it fails, the database stays as it was
                    pg_restore -h "$A8S_HOST" -U "$POSTGRES_USER" -d "$POSTGRES_DB" --clean --if-exists --no-owner --single-transaction --exit-on-error /backup/dump"""),
            "a8s-mysql", new Scripts("mysqladmin -s -h \"$A8S_HOST\" ping", """
                    export MYSQL_PWD="$MYSQL_PASSWORD"
                    mysqldump -h "$A8S_HOST" -u "$MYSQL_USER" --single-transaction --quick --routines --triggers --events --no-tablespaces --set-gtid-purged=OFF "$MYSQL_DATABASE" > /backup/dump.sql
                    gzip -c /backup/dump.sql > /backup/dump""", """
                    export MYSQL_PWD="$MYSQL_PASSWORD"
                    gzip -dc /backup/dump > /backup/dump.sql
                    mysql -h "$A8S_HOST" -u "$MYSQL_USER" "$MYSQL_DATABASE" < /backup/dump.sql"""),
            "a8s-mongodb", new Scripts("mongosh --quiet --host \"$A8S_HOST\" --eval 1", """
                    mongodump --quiet -h "$A8S_HOST" -u "$APP_USERNAME" -p "$APP_PASSWORD" --authenticationDatabase "$APP_DATABASE" -d "$APP_DATABASE" --gzip --archive=/backup/dump""", """
                    mongorestore --quiet -h "$A8S_HOST" -u "$APP_USERNAME" -p "$APP_PASSWORD" --authenticationDatabase "$APP_DATABASE" --nsInclude "$APP_DATABASE.*" --drop --stopOnError --gzip --archive=/backup/dump"""),
            "a8s-redis", new Scripts("redis-cli -h \"$A8S_HOST\" PING", """
                    export REDISCLI_AUTH="$REDIS_PASSWORD"
                    redis-cli --no-auth-warning -h "$A8S_HOST" --user "$REDIS_USERNAME" --rdb /backup/dump""", """
                    # Redis reads such a file only when it starts. So a second one reads it here, and the database copies that one.
                    cp /backup/dump /tmp/dump.rdb
                    redis-server --port 6380 --dir /tmp --dbfilename dump.rdb --save "" --requirepass "$REDIS_PASSWORD" > /tmp/log &
                    here() { REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --no-auth-warning -p 6380 "$@"; }
                    there() { REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --no-auth-warning -h "$A8S_HOST" --user "$REDIS_USERNAME" "$@"; }
                    for i in $(seq 600); do [ "$(here PING 2>/dev/null)" = PONG ] && break; sleep 1; done
                    [ "$(here PING)" = PONG ] || { tail -n 3 /tmp/log >&2; exit 1; }
                    [ "$(there CONFIG SET masterauth "$REDIS_PASSWORD")" = OK ]
                    done=""
                    trap 'there REPLICAOF NO ONE > /dev/null; there CONFIG SET masterauth "" > /dev/null' EXIT
                    [ "$(there REPLICAOF "$A8S_POD_IP" 6380)" = OK ]
                    for i in $(seq 600); do
                      there INFO replication | grep -q "master_link_status:up" && { done=yes; break; }
                      sleep 1
                    done
                    [ -n "$done" ] || { echo "The database did not take over the data in time." >&2; exit 1; }"""));

    private DatabaseJobFactory() {}

    static boolean supports(String chart) {
        return SCRIPTS.containsKey(chart);
    }

    /** @param pod the running pod of the database; its first container is the database itself */
    static ObjectNode job(JsonNode pod, Action action, String name) {
        JsonNode database = pod.path("spec").path("containers").path(0);
        String podName = pod.path("metadata").path("name").asText();
        Scripts scripts = SCRIPTS.get(pod.path("metadata").path("labels").path("app.kubernetes.io/name").asText());

        ObjectNode tool = container("database", database.path("image").asText(),
                // a network policy lets a new pod through only after some seconds
                "set -eu\nfor i in $(seq 30); do " + scripts.reachable() + " > /dev/null 2>&1 && break; sleep 2; done\n"
                        + (action == Action.BACKUP ? scripts.backup() : scripts.restore()));
        ArrayNode env = database.path("env").isArray() ? (ArrayNode) database.path("env").deepCopy() : JSON.createArrayNode();
        env.addObject().put("name", "A8S_HOST").put("value", podName.replaceFirst("-0$", ""));
        env.addObject().put("name", "A8S_POD_IP").putObject("valueFrom").putObject("fieldRef").put("fieldPath", "status.podIP");
        tool.set("env", env);

        ObjectNode transfer = container("storage", CURL_IMAGE, "set -eu\ncurl -fsS --retry 3 --retry-all-errors "
                + (action == Action.BACKUP ? "-T /backup/dump \"$URL\" > /dev/null" : "-o /backup/dump \"$URL\""));
        ObjectNode link = transfer.putArray("env").addObject().put("name", "URL");
        link.putObject("valueFrom").putObject("secretKeyRef").put("name", name).put("key", "url");

        ObjectNode job = JSON.createObjectNode().put("apiVersion", "batch/v1").put("kind", "Job");
        ObjectNode metadata = job.putObject("metadata").put("name", name);
        labels(metadata, podName);
        ObjectNode spec = job.putObject("spec").put("backoffLimit", 0).put("activeDeadlineSeconds", MAX_SECONDS)
                .put("ttlSecondsAfterFinished", 3600);
        ObjectNode template = spec.putObject("template");
        labels(template.putObject("metadata"), podName);
        ObjectNode podSpec = template.putObject("spec").put("restartPolicy", "Never").put("automountServiceAccountToken", false);
        podSpec.putArray("initContainers").add(action == Action.BACKUP ? tool : transfer);
        podSpec.putArray("containers").add(action == Action.BACKUP ? transfer : tool);
        podSpec.putArray("volumes").addObject().put("name", "backup").putObject("emptyDir");
        return job;
    }

    /** Belongs to the job, so Kubernetes deletes both together. */
    static ObjectNode link(String jobName, String jobUid, String url) {
        ObjectNode secret = JSON.createObjectNode().put("apiVersion", "v1").put("kind", "Secret").put("type", "Opaque");
        secret.putObject("metadata").put("name", jobName).putArray("ownerReferences").addObject()
                .put("apiVersion", "batch/v1").put("kind", "Job").put("name", jobName).put("uid", jobUid);
        secret.putObject("stringData").put("url", url);
        return secret;
    }

    /** Never those of the database: its service would send clients to the job. */
    private static void labels(ObjectNode metadata, String pod) {
        metadata.putObject("labels").put("app.kubernetes.io/managed-by", "a8s").put("a8s.io/backup-of", pod);
    }

    private static ObjectNode container(String name, String image, String script) {
        ObjectNode container = JSON.createObjectNode().put("name", name).put("image", image);
        container.putArray("command").add("sh").add("-c").add(script);
        ObjectNode resources = container.putObject("resources");
        resources.putObject("requests").put("cpu", "50m").put("memory", "128Mi");
        resources.putObject("limits").put("cpu", "1").put("memory", "1Gi");
        container.putArray("volumeMounts").addObject().put("name", "backup").put("mountPath", "/backup");
        // its last words explain a failure
        container.put("terminationMessagePolicy", "FallbackToLogsOnError");
        return container;
    }
}
