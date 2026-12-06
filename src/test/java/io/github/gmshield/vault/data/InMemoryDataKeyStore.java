package io.github.gmshield.vault.data;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** {@code vault_data_key} in memory, for tests that run without PostgreSQL. */
public class InMemoryDataKeyStore implements DataKeyStore {

    public final Map<String, WrappedDataKey> rows = new ConcurrentHashMap<>();
    public final AtomicInteger reads = new AtomicInteger();
    public final AtomicInteger finds = new AtomicInteger();

    @Override
    public Optional<WrappedDataKey> latest(UUID ownerId) {
        reads.incrementAndGet();
        return rows.values().stream().filter(row -> row.ownerId().equals(ownerId))
                .max(Comparator.comparingInt(WrappedDataKey::version));
    }

    @Override
    public Optional<WrappedDataKey> find(UUID ownerId, int version) {
        reads.incrementAndGet();
        finds.incrementAndGet();
        return Optional.ofNullable(rows.get(ownerId + "/" + version));
    }

    @Override
    public void insertIfAbsent(WrappedDataKey key) {
        rows.putIfAbsent(key.ownerId() + "/" + key.version(), key);
    }

    @Override
    public int deleteAll(UUID ownerId) {
        int before = rows.size();
        rows.values().removeIf(row -> row.ownerId().equals(ownerId));
        return before - rows.size();
    }

    /** In PostgreSQL's order of the primary key: a uuid compares as unsigned bytes, as its lowercase text does. */
    @Override
    public List<WrappedDataKey> page(UUID afterOwner, int afterVersion, int limit) {
        Comparator<WrappedDataKey> order = Comparator.comparing((WrappedDataKey row) -> row.ownerId().toString())
                .thenComparingInt(WrappedDataKey::version);
        WrappedDataKey after = new WrappedDataKey(afterOwner, afterVersion, new byte[0]);
        return rows.values().stream().filter(row -> order.compare(row, after) > 0).sorted(order).limit(limit).toList();
    }

    @Override
    public boolean replaceWrapped(WrappedDataKey read, byte[] wrapped) {
        boolean[] replaced = {false};
        rows.computeIfPresent(read.ownerId() + "/" + read.version(), (key, row) -> {
            if (Arrays.equals(row.wrapped(), read.wrapped())) {
                replaced[0] = true;
                return new WrappedDataKey(row.ownerId(), row.version(), wrapped.clone());
            }
            return row;
        });
        return replaced[0];
    }

    /** Replaces a stored row as it is, the way a database edit or restore would. */
    public void put(WrappedDataKey key) {
        rows.put(key.ownerId() + "/" + key.version(), key);
    }
}
