package io.github.gmshield.limits.data;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** The counted events in memory. Scanned into every unit context. */
@Component
@Primary
@Profile("unit")
public class InMemoryAbuseEventStore implements AbuseEventStore {

    private record Key(Kind kind, UUID accountId) {
    }

    private final Map<Key, Map<String, Event>> events = new HashMap<>();
    /** When true, every call fails the way a lost Redis connection would. */
    public volatile boolean failing;

    @Override
    public synchronized boolean counted(Kind kind, UUID accountId, String subject) {
        check();
        return events.getOrDefault(new Key(kind, accountId), Map.of()).containsKey(subject);
    }

    @Override
    public synchronized Count count(Kind kind, UUID accountId, String subject, String limit, Instant now,
                                    Duration window, int last) {
        check();
        Map<String, Event> own = events.computeIfAbsent(new Key(kind, accountId), key -> new HashMap<>());
        own.values().removeIf(event -> !event.at().isAfter(now.minus(window)));
        boolean added = own.putIfAbsent(subject, new Event(now, limit)) == null;
        List<Event> all = own.values().stream().sorted(Comparator.comparing(Event::at)).toList();
        return new Count(added, all.size(), all.subList(Math.max(0, all.size() - last), all.size()));
    }

    @Override
    public synchronized void clear(UUID accountId) {
        check();
        events.keySet().removeIf(key -> key.accountId().equals(accountId));
    }

    /** How many events of this kind the account has. */
    public synchronized int size(Kind kind, UUID accountId) {
        return events.getOrDefault(new Key(kind, accountId), Map.of()).size();
    }

    private void check() {
        if (failing) {
            throw new IllegalStateException("Redis is unavailable");
        }
    }
}
