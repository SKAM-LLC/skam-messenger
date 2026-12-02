package com.skammessenger;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Pure state machine; callers serialize access and persist after each transition. */
final class IncomingCallState {
    static final long TTL_MS = 45_000L;
    static final class Session {
        final String ref, token;
        final long expiresAt;
        long deadline;
        boolean bound, consumed;
        Session(String ref, long expiresAt, long deadline, String token, boolean bound, boolean consumed) {
            this.ref = ref; this.expiresAt = expiresAt; this.token = token;
            this.deadline = deadline;
            this.bound = bound; this.consumed = consumed;
        }
    }
    Session current;
    final LinkedHashMap<String, Long> retired = new LinkedHashMap<>();
    static boolean validRef(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    // Server epoch is only invitation identity. Android elapsedRealtime is the
    // sole clock used for expiry, so phone/server clock skew cannot drop calls.
    static boolean validExpiry(long expiresAt) { return expiresAt > 0 && expiresAt <= 9_007_199_254_740_991L; }
    static boolean validDeadline(long deadline, long now) { return now >= 0 && deadline > now && deadline - now <= TTL_MS; }
    static long remaining(Session session, long now) { return session != null && validDeadline(session.deadline, now) ? session.deadline - now : 0; }
    private void retire(String ref, long now) {
        retired.put(ref, now + TTL_MS);
        while (retired.size() > 32) {
            Iterator<Map.Entry<String, Long>> iterator = retired.entrySet().iterator(); iterator.next(); iterator.remove();
        }
    }
    void prune(long now) {
        retired.entrySet().removeIf(entry -> !validDeadline(entry.getValue(), now));
        if (current != null && !validDeadline(current.deadline, now)) {
            retire(current.ref, now);
            current = null;
        }
    }
    Session begin(String ref, long expiresAt, long remainingMs, String token, boolean bound, long now) {
        prune(now);
        if (!validRef(ref) || !validExpiry(expiresAt) || remainingMs <= 0 || remainingMs > TTL_MS ||
            now < 0 || now > Long.MAX_VALUE - TTL_MS || retired.containsKey(ref)) return null;
        if (current != null) {
            if (current.ref.equals(ref)) {
                // Duplicate push/JS bind never extends TTL or refreshes one-shot actions.
                if (current.expiresAt != expiresAt) return null;
                current.deadline = Math.min(current.deadline, now + remainingMs);
                current.bound |= bound;
                return current;
            }
            if (!bound && (current.bound || current.expiresAt >= expiresAt)) return null;
            finish(current.ref, now);
        }
        current = new Session(ref, expiresAt, now + remainingMs, token, bound, false);
        return current;
    }
    Session match(String ref, String token, long now) {
        prune(now);
        if (current == null || current.consumed || !current.ref.equals(ref) ||
            token == null || !current.token.equals(token)) return null;
        return current;
    }
    Session accept(String ref, String token, long now) {
        Session session = match(ref, token, now);
        if (session != null) session.consumed = true;
        return session;
    }
    boolean finish(String ref, long now) {
        prune(now);
        if (!validRef(ref)) return false;
        retire(ref, now);
        if (current == null || !current.ref.equals(ref)) return false;
        current = null;
        return true;
    }
}
