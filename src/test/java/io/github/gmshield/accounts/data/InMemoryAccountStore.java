package io.github.gmshield.accounts.data;

import io.github.gmshield.shared.data.RollbackUndo;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@code account} in memory, with the same unique keys as the table, for tests that run without PostgreSQL. An
 * insert undoes itself when its transaction rolls back.
 */
public class InMemoryAccountStore implements AccountStore {

    /** Story 10.4: the sample library's reserved account, which no list, look-up by address or mailing reaches. */
    static final String RESERVED = "reserved";

    public final Map<UUID, AccountRow> rows = new ConcurrentHashMap<>();
    /**
     * An email fingerprint whose next lookup answers nothing, as when another sign-up of the address commits between
     * the lookup and the insert (a race the test cannot time).
     */
    public volatile byte[] hideNextEmailLookup;
    /** When set, the next insert fails as an unexpected database error would, once (Story 10.5). */
    public final AtomicBoolean failNextInsert = new AtomicBoolean();

    @Override
    public synchronized Insert insert(AccountRow row) {
        if (failNextInsert.getAndSet(false)) {
            throw new IllegalStateException("account insert failed");
        }
        // A password account's null Google fingerprint matches no row, as in SQL.
        boolean identity = rows.containsKey(row.id()) || (row.googleIdFingerprint() != null && rows.values().stream()
                .anyMatch(other -> Arrays.equals(other.googleIdFingerprint(), row.googleIdFingerprint())));
        if (identity || RESERVED.equals(row.tier())
                && rows.values().stream().anyMatch(other -> RESERVED.equals(other.tier()))) {
            return Insert.IDENTITY_EXISTS;
        }
        // The partial unique index: one password account (no Google id) per email fingerprint; reported before a taken
        // username, as JdbcAccountStore does.
        if (row.googleIdFingerprint() == null && !RESERVED.equals(row.tier()) && rows.values().stream()
                .anyMatch(other -> other.googleIdFingerprint() == null && !RESERVED.equals(other.tier())
                        && Arrays.equals(other.emailFingerprint(), row.emailFingerprint()))) {
            return Insert.EMAIL_TAKEN;
        }
        if (usernameTaken(row.usernameFingerprint())) {
            return Insert.USERNAME_TAKEN;
        }
        rows.put(row.id(), row);
        RollbackUndo.onRollback(() -> rows.remove(row.id()));
        return Insert.INSERTED;
    }

    /**
     * Runs once, right after the next {@link #findById} has read its row: a test puts another request's change between
     * a flow's read and its write.
     */
    public volatile Runnable afterNextFindById;
    /** Runs once, after the next lookup by address has read its rows (a change landing in that window). */
    public volatile Runnable afterNextEmailLookup;

    @Override
    public Optional<AccountRow> findById(UUID id) {
        Optional<AccountRow> found = Optional.ofNullable(rows.get(id));
        Runnable after = afterNextFindById;
        if (after != null) {
            afterNextFindById = null;
            after.run();
        }
        return found;
    }

    @Override
    public Optional<AccountRow> findByGoogleIdFingerprint(byte[] fingerprint) {
        return rows.values().stream().filter(row -> row.googleIdFingerprint() != null
                && Arrays.equals(row.googleIdFingerprint(), fingerprint)).findFirst();
    }

    @Override
    public List<AccountRow> findByEmailFingerprint(byte[] fingerprint) {
        byte[] hidden = hideNextEmailLookup;
        if (hidden != null && Arrays.equals(hidden, fingerprint)) {
            hideNextEmailLookup = null;
            return List.of();
        }
        List<AccountRow> found = rows.values().stream().filter(row -> Arrays.equals(row.emailFingerprint(), fingerprint)
                && !RESERVED.equals(row.tier())).toList();
        Runnable after = afterNextEmailLookup;
        if (after != null) {
            afterNextEmailLookup = null;
            after.run();
        }
        return found;
    }

    @Override
    public Optional<AccountRow> findByUsernameFingerprint(byte[] usernameFingerprint) {
        return rows.values().stream().filter(row -> Arrays.equals(row.usernameFingerprint(), usernameFingerprint)
                && !RESERVED.equals(row.tier())).findFirst();
    }

    @Override
    public boolean usernameTaken(byte[] usernameFingerprint) {
        return rows.values().stream().anyMatch(other -> Arrays.equals(other.usernameFingerprint(), usernameFingerprint));
    }

    @Override
    public synchronized boolean updateState(AccountRow row, int expectedSealVersion) {
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return false;
        }
        rows.put(row.id(), current.withState(row.state(), row.confirmed(), row.sealVersion(), row.seal()));
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return true;
    }

    @Override
    public synchronized Update updateCredentials(AccountRow row, int expectedSealVersion) {
        if (rows.values().stream().anyMatch(other -> !other.id().equals(row.id())
                && Arrays.equals(other.usernameFingerprint(), row.usernameFingerprint()))) {
            return Update.USERNAME_TAKEN;
        }
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return Update.STALE;
        }
        rows.put(row.id(), current.withCredentials(row.username(), row.usernameFingerprint(), row.passwordHash(),
                row.termsVersion(), row.termsAcceptedAt(), row.sealVersion(), row.seal()));
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return Update.UPDATED;
    }

    @Override
    public synchronized boolean updatePassword(AccountRow row, int expectedSealVersion) {
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return false;
        }
        rows.put(row.id(), current.withPassword(row.passwordHash(), row.state(), row.confirmed(), row.sealVersion(),
                row.seal()));
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return true;
    }

    @Override
    public synchronized boolean updateEmail(AccountRow row, int expectedSealVersion) {
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return false;
        }
        // The partial unique index: one password account (no Google id) per email fingerprint.
        if (current.googleIdFingerprint() == null && rows.values().stream().anyMatch(other -> !other.id().equals(row.id())
                && other.googleIdFingerprint() == null && Arrays.equals(other.emailFingerprint(), row.emailFingerprint()))) {
            return false;
        }
        rows.put(row.id(), current.withEmail(row.email(), row.emailFingerprint(), row.sealVersion(), row.seal()));
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return true;
    }

    @Override
    public synchronized GoogleUpdate updateGoogle(AccountRow row, int expectedSealVersion) {
        if (rows.values().stream().anyMatch(other -> !other.id().equals(row.id()) && other.googleIdFingerprint() != null
                && Arrays.equals(other.googleIdFingerprint(), row.googleIdFingerprint()))) {
            return GoogleUpdate.GOOGLE_ID_TAKEN;
        }
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return GoogleUpdate.STALE;
        }
        rows.put(row.id(), current.withGoogle(row.googleId(), row.googleIdFingerprint(), row.state(), row.confirmed(),
                row.passwordHash(), row.sealVersion(), row.seal()));
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return GoogleUpdate.UPDATED;
    }

    @Override
    public synchronized boolean updatePreferences(UUID id, String language, String theme, String firstRun) {
        AccountRow current = rows.get(id);
        if (current == null) {
            return false;
        }
        rows.put(id, current.withPreferences(language == null ? current.language() : language,
                theme == null ? current.theme() : theme).withFirstRun(firstRun == null ? current.firstRun() : firstRun));
        RollbackUndo.onRollback(() -> rows.put(id, current));
        return true;
    }

    @Override
    public synchronized boolean updateTerms(UUID id, String termsVersion, Instant acceptedAt) {
        AccountRow current = rows.get(id);
        if (current == null || current.termsVersion().equals(termsVersion)) {
            return false;
        }
        rows.put(id, current.withTerms(termsVersion, acceptedAt));
        RollbackUndo.onRollback(() -> rows.put(id, current));
        return true;
    }

    @Override
    public synchronized boolean updateDeleting(AccountRow row, int expectedSealVersion) {
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return false;
        }
        rows.put(row.id(), row);
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return true;
    }

    /** When each account was created, for the list; an account without an entry: the epoch. */
    public final Map<UUID, Instant> created = new ConcurrentHashMap<>();

    @Override
    public List<ListedAccountRow> page(UUID id, String tier, String state, int offset, int limit) {
        return matching(id, tier, state).map(row -> new ListedAccountRow(row, created.getOrDefault(row.id(), Instant.EPOCH)))
                .sorted(Comparator.comparing(ListedAccountRow::createdAt)
                        .thenComparing(listed -> listed.row().id().toString()).reversed())
                .skip(offset).limit(limit).toList();
    }

    @Override
    public long count(UUID id, String tier, String state) {
        return matching(id, tier, state).count();
    }

    private Stream<AccountRow> matching(UUID id, String tier, String state) {
        return rows.values().stream().filter(row -> (id == null || row.id().equals(id))
                && (tier == null || row.tier().equals(tier)) && (state == null || row.state().equals(state))
                && !RESERVED.equals(row.tier()));
    }

    @Override
    public synchronized boolean delete(UUID id) {
        AccountRow current = rows.remove(id);
        if (current == null) {
            return false;
        }
        RollbackUndo.onRollback(() -> rows.put(id, current));
        return true;
    }

    /** When true, {@link #lockTiers} fails the way a lost database connection would. */
    public volatile boolean failingTiers;
    private final ReentrantLock tiers = new ReentrantLock();

    @Override
    public List<AccountRow> findByIds(Collection<UUID> ids) {
        return rows.values().stream().filter(row -> ids.contains(row.id())).toList();
    }

    @Override
    public List<AccountRow> findByTier(String tier) {
        return rows.values().stream().filter(row -> row.tier().equals(tier)).toList();
    }

    @Override
    public void lockTiers() {
        if (failingTiers) {
            throw new IllegalStateException("the account store is unavailable");
        }
        if (tiers.isHeldByCurrentThread()) {
            return;
        }
        tiers.lock();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                tiers.unlock();
            }
        });
    }

    @Override
    public synchronized boolean updateTier(AccountRow row, int expectedSealVersion) {
        AccountRow current = rows.get(row.id());
        if (current == null || current.sealVersion() != expectedSealVersion) {
            return false;
        }
        rows.put(row.id(), current.withTier(row.tier(), row.sealVersion(), row.seal()));
        RollbackUndo.onRollback(() -> rows.put(row.id(), current));
        return true;
    }

    /** PostgreSQL's order of uuids: by their bytes, unsigned. */
    static final Comparator<UUID> UUID_ORDER = Comparator
            .comparing((UUID id) -> id.getMostSignificantBits(), Long::compareUnsigned)
            .thenComparing(UUID::getLeastSignificantBits, Long::compareUnsigned);

    @Override
    public Optional<UUID> highestId() {
        return rows.keySet().stream().max(UUID_ORDER);
    }

    @Override
    public long countRecipients(UUID upTo) {
        return recipients(null, upTo).count();
    }

    @Override
    public List<AccountRow> recipientsAfter(UUID after, UUID upTo, int limit) {
        return recipients(after, upTo).limit(limit).toList();
    }

    private Stream<AccountRow> recipients(UUID after, UUID upTo) {
        return rows.values().stream()
                .filter(row -> (after == null || UUID_ORDER.compare(row.id(), after) > 0)
                        && UUID_ORDER.compare(row.id(), upTo) <= 0 && row.confirmed() && !RESERVED.equals(row.tier())
                        && ("active".equals(row.state()) || "blocked".equals(row.state())))
                .sorted(Comparator.comparing(AccountRow::id, UUID_ORDER));
    }

    /** Replaces a stored row as it is, the way a direct database edit would. */
    public void put(AccountRow row) {
        rows.put(row.id(), row);
    }
}
