package co.istad.cluster.application.rest;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;
import java.util.regex.Pattern;

/** Reads how a cluster sends its metrics, and for gRPC the address central monitoring connects to. */
final class MonitoringChoice {

    static final String REMOTE_WRITE = "remote_write";
    static final String GRPC = "thanos_sidecar";
    static final int GRPC_PORT = 30901;

    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    private static final Pattern HOSTNAME = Pattern.compile(
            "(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]*[a-z0-9]");

    private MonitoringChoice() {}

    /** @return the chosen mode, or null when none was sent */
    static String readMode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        if (!mode.equals(GRPC) && !mode.equals(REMOTE_WRITE)) {
            throw refuse("Unknown monitoring mode. Use thanos_sidecar or remote_write.");
        }
        return mode;
    }

    /** Applies what was sent; nothing sent changes nothing. Checks everything before it changes the cluster. */
    static void apply(ClusterAggregate cluster, String rawMode, String rawHost, Integer rawPort) {
        String mode = readMode(rawMode);
        String host = rawHost == null || rawHost.isBlank() ? null : readHost(rawHost);
        if (rawPort != null && (rawPort < 1 || rawPort > 65535)) {
            throw refuse("The port must be a number from 1 to 65535.");
        }
        if (mode != null) cluster.setSpokeMetricsMode(mode);
        if (REMOTE_WRITE.equals(mode)) {
            cluster.setMetricsHost(null);
            cluster.setMetricsPort(null);
        } else if (host != null) {
            cluster.setMetricsHost(host);
            cluster.setMetricsPort(rawPort != null ? rawPort : GRPC_PORT);
        }
    }

    static String addressOf(ClusterAggregate cluster) {
        return cluster.metricsAddress();
    }

    /** @return APPROVED, REFUSED, BLOCKED (the check failed) or WAITING; null for clusters that do not use gRPC */
    static String approvalOf(ClusterAggregate cluster) {
        if (cluster.metricsAddress() == null) return null;
        return cluster.metricsApproved() ? "APPROVED" : cluster.metricsRefused() ? "REFUSED"
                : cluster.metricsProblemNow() != null ? "BLOCKED" : "WAITING";
    }

    private static String readHost(String raw) {
        String host = raw.trim().toLowerCase(Locale.ROOT);
        var ip = IPV4.matcher(host);
        if (ip.matches()) {
            int[] part = new int[4];
            for (int i = 0; i < 4; i++) {
                part[i] = Integer.parseInt(ip.group(i + 1));
                if (part[i] > 255) throw refuse("That is not a valid IP address.");
            }
            if (isPrivate(part)) {
                throw refuse("That is a private address. Central monitoring needs the VM's public IP.");
            }
            return host;
        }
        boolean internal = host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".svc") || host.endsWith(".localhost");
        if (internal || !HOSTNAME.matcher(host).matches()) {
            throw refuse("Enter a public IP or hostname only, such as 203.0.113.10, without https:// or a path.");
        }
        return host;
    }

    private static boolean isPrivate(int[] p) {
        return p[0] == 0 || p[0] == 10 || p[0] == 127 || p[0] >= 224
                || (p[0] == 172 && p[1] >= 16 && p[1] <= 31)
                || (p[0] == 192 && p[1] == 168)
                || (p[0] == 169 && p[1] == 254)
                || (p[0] == 100 && p[1] >= 64 && p[1] <= 127);
    }

    private static ResponseStatusException refuse(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
