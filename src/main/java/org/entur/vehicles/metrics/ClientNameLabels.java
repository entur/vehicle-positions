package org.entur.vehicles.metrics;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns the name a client sends into the value of the EtClientName tag. The name is whatever the
 * client sends, and each one becomes a set of Prometheus series, so the number of names that get
 * their own value is capped: the first {@link #MAX_NAMES} seen since the pod started keep it, and
 * later ones are counted as {@link #OTHER}. A counter cannot be dropped and brought back without
 * restarting from zero, so the names that keep their value are not re-ranked by use.
 *
 * <p>In prd a pod sees about 300 names in its first five hours and 500 in two days, most of them
 * small real clients; the cap leaves room for twice that.
 */
class ClientNameLabels {

    static final int MAX_NAMES = 1000;
    /** The longest name seen in prd is 64 characters */
    static final int MAX_LENGTH = 64;
    static final String OTHER = "other";

    private final int maxNames;
    private final Set<String> names = ConcurrentHashMap.newKeySet();

    ClientNameLabels() {
        this(MAX_NAMES);
    }

    ClientNameLabels(int maxNames) {
        this.maxNames = maxNames;
    }

    /** "" for no name, the name itself while there is room, otherwise {@link #OTHER} */
    String label(String clientName) {
        if (clientName == null || clientName.isEmpty()) {
            return "";
        }
        if (names.contains(clientName)) {
            return clientName;
        }
        if (!isPrintable(clientName)) {
            return OTHER;
        }
        synchronized (names) {
            if (names.contains(clientName) || names.size() < maxNames) {
                names.add(clientName);
                return clientName;
            }
        }
        return OTHER;
    }

    /** Printable ASCII, as real names are: spaces and punctuation such as "/", "(" and ";" occur */
    private static boolean isPrintable(String clientName) {
        if (clientName.length() > MAX_LENGTH) {
            return false;
        }
        for (int i = 0; i < clientName.length(); i++) {
            char c = clientName.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }
}
