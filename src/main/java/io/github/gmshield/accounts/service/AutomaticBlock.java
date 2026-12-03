package io.github.gmshield.accounts.service;

import java.time.Instant;
import java.util.List;

/**
 * Why and until when an account is blocked automatically (Story 9.8): the kind of event ({@code limit}, {@code upload} or
 * {@code rate}), how many were counted, and the last {@link #EVENTS} of them, oldest first.
 */
public record AutomaticBlock(String kind, long count, List<Event> events, Instant startedAt, Instant endsAt) {

    /** How many events are kept. */
    public static final int EVENTS = 10;
    public static final String KIND_LIMIT = "limit";

    public AutomaticBlock {
        events = List.copyOf(events);
    }

    /** When an event happened, and which limit refused it; null when the kind is not {@code limit}. */
    public record Event(Instant at, String limit) {
    }

    /** What reached its threshold. */
    public record Reason(String kind, long count, List<Event> events) {

        public Reason {
            events = List.copyOf(events);
        }
    }
}
