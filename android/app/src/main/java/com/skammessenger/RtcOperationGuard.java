package com.skammessenger;

import java.util.ArrayList;
import java.util.LinkedHashSet;

/** Accessed only on the RTC executor; ties callbacks and promises to one owner. */
final class RtcOperationGuard<T> {
    static final class Ticket<T> {
        final T owner;
        final long generation;
        final Runnable cancelled;
        boolean settled;
        Ticket(T owner, long generation, Runnable cancelled) {
            this.owner = owner; this.generation = generation; this.cancelled = cancelled;
        }
    }
    private T owner;
    private long generation;
    private final LinkedHashSet<Ticket<T>> pending = new LinkedHashSet<>();
    long generation() { return generation; }
    void attach(T next) {
        if (next == null || owner != null) throw new IllegalStateException("Invalid RTC owner");
        owner = next;
    }
    boolean current(T candidate, long epoch) { return candidate != null && candidate == owner && epoch == generation; }
    Ticket<T> track(Runnable cancelled) {
        if (owner == null) throw new IllegalStateException("No RTC owner");
        Ticket<T> ticket = new Ticket<>(owner, generation, cancelled);
        pending.add(ticket);
        return ticket;
    }
    boolean live(Ticket<T> ticket) { return !ticket.settled && current(ticket.owner, ticket.generation); }
    boolean complete(Ticket<T> ticket) {
        if (!live(ticket)) return false;
        ticket.settled = true; pending.remove(ticket);
        return true;
    }
    void clear() {
        owner = null; generation++;
        ArrayList<Ticket<T>> cancelled = new ArrayList<>(pending);
        pending.clear();
        for (Ticket<T> ticket : cancelled) ticket.settled = true;
        for (Ticket<T> ticket : cancelled) {
            try { ticket.cancelled.run(); }
            catch (RuntimeException ignored) { /* One detached bridge call cannot prevent resource cleanup. */ }
        }
    }
}
