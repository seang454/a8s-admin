package co.istad.cluster.infrastructure.helm.adapter;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tries a customer's gRPC port from here. Only central monitoring should get in, so when A8S does too, the port
 * is open to others as well. The owner typed the address, so it must never lead to a private machine.
 */
class OpenPortCheck {

    private static final int TIMEOUT_MILLIS = 3000;
    /** An open port is checked again sooner, so the warning goes away soon after it is fixed. */
    private static final long CLOSED_FOR_MILLIS = 5 * 60_000;
    private static final long OPEN_FOR_MILLIS = 60_000;

    private final Map<String, Answer> answers = new ConcurrentHashMap<>();

    private record Answer(boolean open, long until) {}

    boolean isOpen(String host, int port) {
        long now = System.currentTimeMillis();
        String key = host + ":" + port;
        Answer known = answers.get(key);
        if (known != null && known.until() > now) return known.open();
        boolean open = connects(host, port);
        answers.values().removeIf(answer -> answer.until() <= now);
        answers.put(key, new Answer(open, now + (open ? OPEN_FOR_MILLIS : CLOSED_FOR_MILLIS)));
        return open;
    }

    private boolean connects(String host, int port) {
        try {
            // Connect to exactly the address that was checked; asking DNS twice could give another one.
            InetAddress address = InetAddress.getByName(host);
            if (!isAllowed(address)) return false;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, port), TIMEOUT_MILLIS);
                return true;
            }
        } catch (Exception ex) {
            return false;
        }
    }

    /** Overridden in tests, which have nothing but this machine to connect to. */
    protected boolean isAllowed(InetAddress address) {
        return isPublic(address);
    }

    static boolean isPublic(InetAddress address) {
        if (!(address instanceof Inet4Address) || address.isAnyLocalAddress() || address.isLoopbackAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        int first = address.getAddress()[0] & 0xff;
        int second = address.getAddress()[1] & 0xff;
        return first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127);
    }
}
