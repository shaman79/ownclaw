package com.ownclaw.auth;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Slows down guessing a password: after {@link #FREE} failed logins in a row an address waits before
 * its next attempt, ten seconds at first and twice as long after each further failure, up to fifteen
 * minutes. A wrong current password, when one is to be changed, is a failed login too. A login that
 * succeeds clears it, whichever account it was to. Each address waits for its
 * own failures only, so nobody can keep the owner out by failing from somewhere else.
 */
public final class LoginBrake {

    /** Failed logins in a row before an address has to wait. */
    static final int FREE = 5;
    private static final Duration FIRST_WAIT = Duration.ofSeconds(10);
    private static final Duration LONGEST_WAIT = Duration.ofMinutes(15);
    /** How long after its last wait an address's failures still count, to the hour. */
    private static final Duration REMEMBERED = Duration.ofDays(1);
    private static final Duration BETWEEN_SWEEPS = Duration.ofHours(1);

    /** An address's attempts since its last success, and when it may make the next. */
    private record Attempts(int count, Instant next) {}

    private final Map<String, Attempts> byAddress = new HashMap<>();
    private final Clock clock;
    private Instant nextSweep = Instant.MIN;

    public LoginBrake(Clock clock) {
        this.clock = clock;
    }

    /**
     * Counts an attempt from {@code address} that may be made now, or says how long until one may.
     * Counted before the password is checked, which takes a moment: attempts sent all at once would
     * otherwise all be let through before the first had failed.
     *
     * @return zero when the attempt may be made
     */
    public synchronized Duration attempt(String address) {
        Instant now = clock.instant();
        // Not at every attempt: with many addresses remembered, everybody's login would wait for it.
        if (!now.isBefore(nextSweep)) {
            byAddress.values().removeIf(a -> a.next().plus(REMEMBERED).isBefore(now));
            nextSweep = now.plus(BETWEEN_SWEEPS);
        }
        Attempts before = byAddress.get(address);
        if (before != null && now.isBefore(before.next())) return Duration.between(now, before.next());
        int count = before == null ? 1 : before.count() + 1;
        byAddress.put(address, new Attempts(count, now.plus(waitAfter(count))));
        return Duration.ZERO;
    }

    /** The attempt from {@code address} was a login: its failures are forgotten. */
    public synchronized void succeeded(String address) {
        byAddress.remove(address);
    }

    private static Duration waitAfter(int failures) {
        if (failures < FREE) return Duration.ZERO;
        Duration wait = FIRST_WAIT.multipliedBy(1L << Math.min(failures - FREE, 10));
        return wait.compareTo(LONGEST_WAIT) < 0 ? wait : LONGEST_WAIT;
    }

    /**
     * The address a login comes from: the visitor's as Cloudflare names it, which replaces whatever a
     * visitor sends under that name, or the connection's own when the request names none. Whoever
     * reaches this port or its proxy past Cloudflare can name any address: the local network, and the
     * skills on this machine. An IPv6 address counts as its network's (the first 56 bits), which one
     * household can have whole.
     */
    public static String addressOf(HttpServletRequest request) {
        String visitor = request.getHeader("CF-Connecting-IP");
        String address = visitor == null || visitor.isBlank() ? request.getRemoteAddr() : visitor.strip();
        // Only what can be nothing but an IPv6 address is parsed: a name would be looked up.
        if (!address.contains(":") || !address.matches("[0-9a-fA-F:.]+")) return address;
        try {
            byte[] bytes = InetAddress.getByName(address).getAddress();
            if (bytes.length != 16) return address;
            Arrays.fill(bytes, 7, 16, (byte) 0);
            return InetAddress.getByAddress(bytes).getHostAddress() + "/56";
        } catch (UnknownHostException notAnAddress) {
            return address;
        }
    }
}
