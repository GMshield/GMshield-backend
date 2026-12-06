package io.github.gmshield.vault.service;

import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.WrappedDataKey;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One data key per owner, created on first use and stored wrapped by the master key under AAD
 * that names the owner and the version. Unwrapped keys are kept in a bounded in-memory map and
 * are never logged.
 *
 * <p>Replacing the master key (F6): a stored key that the master key does not open is opened under the previous
 * master key, when one is set, and {@link #rewrapAll} wraps every such key again under the master key. The wrap format
 * stays the same (no key id): after the re-wrap every row is what the previous release writes and reads (AD-27).
 */
@Component
class DataKeys {

    static final int FIRST_VERSION = 1;
    static final int CACHE_SIZE = 4096;
    /** Rows read at once by {@link #rewrapAll}. */
    static final int REWRAP_PAGE = 500;
    /** At most this many {@code vault.data_key_failed} lines per pass of {@link #rewrapAll}; the count stays exact. */
    static final int FAILED_LINES = 20;
    private static final byte WRAP_FORMAT = 1;
    private static final Logger log = LoggerFactory.getLogger(DataKeys.class);

    private final DataKeyStore store;
    private final VaultKeys keys;
    private final Map<CacheKey, SecretKey> unwrapped = Collections.synchronizedMap(lru());
    private final Map<UUID, Integer> current = Collections.synchronizedMap(lru());

    DataKeys(DataKeyStore store, VaultKeys keys) {
        this.store = store;
        this.keys = keys;
    }

    record Current(int version, SecretKey key) {
    }

    /** The owner's newest data key, created when the owner has none. */
    Current current(UUID ownerId) {
        Integer version = current.get(ownerId);
        if (version != null) {
            SecretKey key = unwrapped.get(new CacheKey(ownerId, version));
            if (key != null) {
                return new Current(version, key);
            }
        }
        Optional<WrappedDataKey> stored = store.latest(ownerId);
        if (stored.isEmpty()) {
            byte[] fresh = VaultCrypto.randomBytes(VaultCrypto.KEY_BYTES);
            store.insertIfAbsent(new WrappedDataKey(ownerId, FIRST_VERSION, wrap(ownerId, FIRST_VERSION, fresh)));
            Arrays.fill(fresh, (byte) 0);
            stored = store.latest(ownerId);   // another request may have created it first: use the stored one
        }
        WrappedDataKey latest = stored.orElseThrow(() -> new IllegalStateException("data key not stored"));
        SecretKey key = unwrapAndCache(latest);
        current.put(ownerId, latest.version());
        return new Current(latest.version(), key);
    }

    /** The owner's data key of that version; an unknown version or a failed unwrap is an integrity failure. */
    SecretKey byVersion(UUID ownerId, int version) {
        SecretKey cached = unwrapped.get(new CacheKey(ownerId, version));
        if (cached != null) {
            return cached;
        }
        if (version < FIRST_VERSION) {
            throw failure(ownerId, version);
        }
        WrappedDataKey stored = store.find(ownerId, version).orElseThrow(() -> failure(ownerId, version));
        return unwrapAndCache(stored);
    }

    /** Whether the owner has a data key stored (Story 8.7); never creates one. */
    boolean exists(UUID ownerId) {
        return store.latest(ownerId).isPresent();
    }

    /**
     * Destroys the owner's data keys (Story 8.7): dropped from memory, deleted from the store, and dropped again (a use
     * that read one meanwhile). Answers how many stored keys went.
     */
    int destroy(UUID ownerId) {
        forget(ownerId);
        int deleted = store.deleteAll(ownerId);
        forget(ownerId);
        log.atInfo().addKeyValue("ownerId", ownerId).addKeyValue("keys", deleted).log("vault.data_keys_destroyed");
        return deleted;
    }

    /** Drops the owner's keys from memory, so the next use reads them from the store again. */
    void forget(UUID ownerId) {
        current.remove(ownerId);
        synchronized (unwrapped) {
            unwrapped.keySet().removeIf(key -> key.ownerId().equals(ownerId));
        }
    }

    /**
     * What one pass of {@link #rewrapAll} found, in rows: wrapped again under the master key; already under it; still
     * under the previous key only (not written: the restore check, or another wrap found in the row); under no key held
     * (the first {@link #FAILED_LINES} of a pass logged as {@code vault.data_key_failed}); gone before it could be written (a deletion meanwhile).
     */
    record RewrapCounts(int rewrapped, int current, int left, int unreadable, int gone) {
    }

    /**
     * Checks every stored data key against the keys held, in pages (F6). With {@code write}, a key that opens only under
     * the previous master key is wrapped again under the master key (same owner, version and key, a fresh nonce, the same
     * AAD), and its row is replaced only if it still holds the wrap that was read; without it (the restore check) nothing
     * is written and such a key counts as {@code left}. A key under no key held is counted, never written, and logged as
     * {@code vault.data_key_failed} (the first {@link #FAILED_LINES} of the pass only). The keys stay out of the logs.
     */
    RewrapCounts rewrapAll(boolean write) {
        int[] counts = new int[5];
        int[] failedLines = {0};
        UUID afterOwner = DataKeyStore.START;
        int afterVersion = 0;
        while (true) {
            List<WrappedDataKey> page = store.page(afterOwner, afterVersion, REWRAP_PAGE);
            for (WrappedDataKey row : page) {
                counts[rewrapOne(row, write, failedLines).ordinal()]++;
            }
            if (page.size() < REWRAP_PAGE) {
                break;
            }
            WrappedDataKey last = page.getLast();
            afterOwner = last.ownerId();
            afterVersion = last.version();
        }
        return new RewrapCounts(counts[Outcome.REWRAPPED.ordinal()], counts[Outcome.CURRENT.ordinal()],
                counts[Outcome.LEFT.ordinal()], counts[Outcome.UNREADABLE.ordinal()], counts[Outcome.GONE.ordinal()]);
    }

    /** Whether a previous master key is held. */
    boolean hasPreviousMaster() {
        return keys.previousMaster().isPresent();
    }

    private enum Outcome { REWRAPPED, CURRENT, LEFT, UNREADABLE, GONE }

    private Outcome rewrapOne(WrappedDataKey row, boolean write, int[] failedLines) {
        byte[] raw = open(row, keys.master());
        if (raw != null) {
            Arrays.fill(raw, (byte) 0);
            return Outcome.CURRENT;
        }
        raw = openUnderPrevious(row);
        if (raw == null) {
            logFailureWithin(row, failedLines);
            return Outcome.UNREADABLE;
        }
        try {
            if (!write) {
                return Outcome.LEFT;
            }
            if (store.replaceWrapped(row, wrap(row.ownerId(), row.version(), raw))) {
                return Outcome.REWRAPPED;
            }
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
        // The row changed meanwhile: gone (a deletion), or wrapped again by another backend.
        Optional<WrappedDataKey> now = store.find(row.ownerId(), row.version());
        if (now.isEmpty()) {
            return Outcome.GONE;
        }
        return classify(now.get(), failedLines);
    }

    /** Where a row stands now, writing nothing. */
    private Outcome classify(WrappedDataKey row, int[] failedLines) {
        byte[] raw = open(row, keys.master());
        if (raw != null) {
            Arrays.fill(raw, (byte) 0);
            return Outcome.CURRENT;
        }
        raw = openUnderPrevious(row);
        if (raw != null) {
            Arrays.fill(raw, (byte) 0);
            return Outcome.LEFT;
        }
        logFailureWithin(row, failedLines);
        return Outcome.UNREADABLE;
    }

    private SecretKey unwrapAndCache(WrappedDataKey stored) {
        byte[] raw = open(stored, keys.master());
        if (raw == null) {
            raw = openUnderPrevious(stored);
        }
        if (raw == null) {
            throw failure(stored.ownerId(), stored.version());
        }
        SecretKey key = VaultCrypto.aesKey(raw);
        Arrays.fill(raw, (byte) 0);
        unwrapped.put(new CacheKey(stored.ownerId(), stored.version()), key);
        return key;
    }

    /** The raw data key under the previous master key, or null when there is none or it does not open the row. */
    private byte[] openUnderPrevious(WrappedDataKey stored) {
        Optional<SecretKey> previous = keys.previousMaster();
        return previous.isPresent() ? open(stored, previous.get()) : null;
    }

    /** The raw data key of a stored row under {@code master}, or null when the row is not a wrap of a key under it. */
    private static byte[] open(WrappedDataKey stored, SecretKey master) {
        byte[] wrapped = stored.wrapped();
        if (wrapped == null || wrapped.length == 0 || wrapped[0] != WRAP_FORMAT) {
            return null;
        }
        byte[] raw = VaultCrypto.open(master, aad(stored.ownerId(), stored.version()), wrapped, 1);
        if (raw != null && raw.length != VaultCrypto.KEY_BYTES) {
            Arrays.fill(raw, (byte) 0);
            return null;
        }
        return raw;
    }

    /** A data key wrapped under the master key, as stored (package-private for the tests). */
    byte[] wrap(UUID ownerId, int version, byte[] dataKey) {
        return VaultCrypto.concat(new byte[] {WRAP_FORMAT}, VaultCrypto.seal(keys.master(), aad(ownerId, version), dataKey));
    }

    private static byte[] aad(UUID ownerId, int version) {
        return VaultCrypto.concat(VaultCrypto.lengthPrefixed("gmshield/vault/data-key/v1", ownerId.toString()),
                ByteBuffer.allocate(4).putInt(version).array());
    }

    private static IntegrityException failure(UUID ownerId, int version) {
        logFailure(ownerId, version);
        return new IntegrityException();
    }

    /** The failure line of a pass, only while fewer than {@link #FAILED_LINES} were written in it. */
    private static void logFailureWithin(WrappedDataKey row, int[] failedLines) {
        if (failedLines[0] < FAILED_LINES) {
            failedLines[0]++;
            logFailure(row.ownerId(), row.version());
        }
    }

    private static void logFailure(UUID ownerId, int version) {
        log.atWarn().addKeyValue("ownerId", ownerId).addKeyValue("keyVersion", version).log("vault.data_key_failed");
    }

    private static <K, V> LinkedHashMap<K, V> lru() {
        return new LinkedHashMap<>(256, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > CACHE_SIZE;
            }
        };
    }

    private record CacheKey(UUID ownerId, int version) {
    }
}
