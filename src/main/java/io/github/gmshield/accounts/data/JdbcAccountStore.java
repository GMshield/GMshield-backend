package io.github.gmshield.accounts.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code account} through {@link JdbcClient}. The client is looked up on first use, so the unit tests,
 * which start without a database, can still create the application. A taken unique key is found with
 * {@code on conflict do nothing}: after it, the row that holds the key is committed and visible.
 */
@Repository
class JdbcAccountStore implements AccountStore {

    private static final String FIELDS = "select id, tier, state, confirmed, google_id, google_id_fingerprint, email,"
            + " email_fingerprint, username, username_fingerprint, password_hash, terms_version, terms_accepted_at, seal_version,"
            + " seal, language, theme, first_run";
    private static final String COLUMNS = FIELDS + " from account ";
    /** Story 10.4: the sample library's reserved account, which no list, look-up by address or mailing reaches. */
    private static final String NOT_RESERVED = "tier <> 'reserved'";
    /** The accounts of the list (Story 9.5), each filter off when null; never the reserved account (Story 10.4). */
    private static final String MATCHING = " from account where (cast(:id as uuid) is null or id = :id)"
            + " and (cast(:tier as text) is null or tier = :tier) and (cast(:state as text) is null or state = :state)"
            + " and " + NOT_RESERVED;

    /** The recipients of an incident notice (Story 10.3), as stored, up to {@code :upTo}. */
    private static final String RECIPIENTS = "id <= :upTo and confirmed and state in ('active', 'blocked') and "
            + NOT_RESERVED;

    /** The lock of tier changes ({@code pg_advisory_xact_lock(int, int)}): the story's number, and one lock. */
    private static final int TIER_LOCK_SPACE = 9001;
    private static final int TIER_LOCK = 1;

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcAccountStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Insert insert(AccountRow row) {
        int inserted = jdbc.getObject().sql("insert into account (id, tier, state, confirmed, google_id,"
                        + " google_id_fingerprint, email, email_fingerprint, username, username_fingerprint, password_hash,"
                        + " terms_version, terms_accepted_at, seal_version, seal, first_run) values (:id, :tier, :state,"
                        + " :confirmed, :googleId, :googleIdFingerprint, :email, :emailFingerprint, :username,"
                        + " :usernameFingerprint, :passwordHash, :termsVersion, :termsAcceptedAt, :sealVersion, :seal,"
                        + " :firstRun) on conflict do nothing")
                .param("id", row.id())
                .param("tier", row.tier())
                .param("state", row.state())
                .param("confirmed", row.confirmed())
                .param("googleId", row.googleId(), java.sql.Types.BINARY)
                .param("googleIdFingerprint", row.googleIdFingerprint(), java.sql.Types.BINARY)
                .param("email", row.email())
                .param("emailFingerprint", row.emailFingerprint())
                .param("username", row.username())
                .param("usernameFingerprint", row.usernameFingerprint())
                .param("passwordHash", row.passwordHash(), java.sql.Types.VARCHAR)
                .param("termsVersion", row.termsVersion())
                .param("termsAcceptedAt", OffsetDateTime.ofInstant(row.termsAcceptedAt(), ZoneOffset.UTC))
                .param("sealVersion", row.sealVersion())
                .param("seal", row.seal())
                .param("firstRun", row.firstRun())
                .update();
        if (inserted == 1) {
            return Insert.INSERTED;
        }
        // `exists` always answers true or false; TRUE.equals also covers the nullable result type (Sonar S2259).
        // A password account's null Google fingerprint matches no row.
        boolean identityExists = Boolean.TRUE.equals(jdbc.getObject()
                .sql("select exists (select 1 from account where id = :id or google_id_fingerprint = :googleIdFingerprint)")
                .param("id", row.id())
                .param("googleIdFingerprint", row.googleIdFingerprint(), java.sql.Types.BINARY)
                .query(Boolean.class).single());
        if (identityExists) {
            return Insert.IDENTITY_EXISTS;
        }
        // A password row whose address has a password account is EMAIL_TAKEN even when its username is taken too: the
        // same form sent twice answers as a known address, not as a taken username.
        if (row.googleIdFingerprint() == null && Boolean.TRUE.equals(jdbc.getObject()
                .sql("select exists (select 1 from account where email_fingerprint = :fingerprint and google_id is null"
                        + " and " + NOT_RESERVED + ")")
                .param("fingerprint", row.emailFingerprint())
                .query(Boolean.class).single())) {
            return Insert.EMAIL_TAKEN;
        }
        return Insert.USERNAME_TAKEN;
    }

    @Override
    public List<AccountRow> findByEmailFingerprint(byte[] fingerprint) {
        return jdbc.getObject().sql(COLUMNS + "where email_fingerprint = :fingerprint and " + NOT_RESERVED
                        + " order by created_at, id")
                .param("fingerprint", fingerprint)
                .query(JdbcAccountStore::row)
                .list();
    }

    @Override
    public Optional<AccountRow> findByUsernameFingerprint(byte[] usernameFingerprint) {
        return jdbc.getObject().sql(COLUMNS + "where username_fingerprint = :fingerprint and " + NOT_RESERVED)
                .param("fingerprint", usernameFingerprint)
                .query(JdbcAccountStore::row)
                .optional();
    }

    @Override
    public boolean usernameTaken(byte[] usernameFingerprint) {
        return Boolean.TRUE.equals(jdbc.getObject()
                .sql("select exists (select 1 from account where username_fingerprint = :fingerprint)")
                .param("fingerprint", usernameFingerprint)
                .query(Boolean.class).single());
    }

    @Override
    public boolean updateState(AccountRow row, int expectedSealVersion) {
        return jdbc.getObject().sql("update account set state = :state, confirmed = :confirmed,"
                        + " seal_version = :sealVersion, seal = :seal, updated_at = now()"
                        + " where id = :id and seal_version = :expected")
                .param("state", row.state())
                .param("confirmed", row.confirmed())
                .param("sealVersion", row.sealVersion())
                .param("seal", row.seal())
                .param("id", row.id())
                .param("expected", expectedSealVersion)
                .update() == 1;
    }

    @Override
    public boolean updatePassword(AccountRow row, int expectedSealVersion) {
        return jdbc.getObject().sql("update account set password_hash = :passwordHash, state = :state,"
                        + " confirmed = :confirmed, seal_version = :sealVersion, seal = :seal, updated_at = now()"
                        + " where id = :id and seal_version = :expected")
                .param("passwordHash", row.passwordHash(), java.sql.Types.VARCHAR)
                .param("state", row.state())
                .param("confirmed", row.confirmed())
                .param("sealVersion", row.sealVersion())
                .param("seal", row.seal())
                .param("id", row.id())
                .param("expected", expectedSealVersion)
                .update() == 1;
    }

    @Override
    public Optional<AccountRow> findById(UUID id) {
        return jdbc.getObject().sql(COLUMNS + "where id = :id").param("id", id).query(JdbcAccountStore::row).optional();
    }

    @Override
    public Optional<AccountRow> findByGoogleIdFingerprint(byte[] fingerprint) {
        return jdbc.getObject().sql(COLUMNS + "where google_id_fingerprint = :fingerprint")
                .param("fingerprint", fingerprint)
                .query(JdbcAccountStore::row)
                .optional();
    }

    @Override
    public Update updateCredentials(AccountRow row, int expectedSealVersion) {
        int updated;
        try {
            updated = jdbc.getObject().sql("update account set username = :username,"
                            + " username_fingerprint = :usernameFingerprint, password_hash = :passwordHash,"
                            + " terms_version = :termsVersion, terms_accepted_at = :termsAcceptedAt,"
                            + " seal_version = :sealVersion, seal = :seal, updated_at = now()"
                            + " where id = :id and seal_version = :expected and not exists (select 1 from account other"
                            + " where other.username_fingerprint = :usernameFingerprint and other.id <> :id)")
                    .param("username", row.username())
                    .param("usernameFingerprint", row.usernameFingerprint())
                    .param("passwordHash", row.passwordHash(), java.sql.Types.VARCHAR)
                    .param("termsVersion", row.termsVersion())
                    .param("termsAcceptedAt", OffsetDateTime.ofInstant(row.termsAcceptedAt(), ZoneOffset.UTC))
                    .param("sealVersion", row.sealVersion())
                    .param("seal", row.seal())
                    .param("id", row.id())
                    .param("expected", expectedSealVersion)
                    .update();
        } catch (DuplicateKeyException raced) {
            // Another transaction took the username at the same moment; this transaction is failed and must end.
            return Update.USERNAME_TAKEN;
        }
        if (updated == 1) {
            return Update.UPDATED;
        }
        boolean held = Boolean.TRUE.equals(jdbc.getObject()
                .sql("select exists (select 1 from account where username_fingerprint = :fingerprint and id <> :id)")
                .param("fingerprint", row.usernameFingerprint())
                .param("id", row.id())
                .query(Boolean.class).single());
        return held ? Update.USERNAME_TAKEN : Update.STALE;
    }

    @Override
    public boolean updateEmail(AccountRow row, int expectedSealVersion) {
        try {
            return jdbc.getObject().sql("update account set email = :email, email_fingerprint = :emailFingerprint,"
                            + " seal_version = :sealVersion, seal = :seal, updated_at = now()"
                            + " where id = :id and seal_version = :expected")
                    .param("email", row.email())
                    .param("emailFingerprint", row.emailFingerprint())
                    .param("sealVersion", row.sealVersion())
                    .param("seal", row.seal())
                    .param("id", row.id())
                    .param("expected", expectedSealVersion)
                    .update() == 1;
        } catch (DuplicateKeyException taken) {
            // Another password account holds the address (the partial unique index); this transaction is failed and
            // must end.
            return false;
        }
    }

    @Override
    public GoogleUpdate updateGoogle(AccountRow row, int expectedSealVersion) {
        int updated;
        try {
            updated = jdbc.getObject().sql("update account set google_id = :googleId,"
                            + " google_id_fingerprint = :googleIdFingerprint, state = :state, confirmed = :confirmed,"
                            + " password_hash = :passwordHash, seal_version = :sealVersion, seal = :seal, updated_at = now()"
                            + " where id = :id and seal_version = :expected and not exists (select 1 from account other"
                            + " where other.google_id_fingerprint = :googleIdFingerprint and other.id <> :id)")
                    .param("googleId", row.googleId(), java.sql.Types.BINARY)
                    .param("googleIdFingerprint", row.googleIdFingerprint(), java.sql.Types.BINARY)
                    .param("state", row.state())
                    .param("confirmed", row.confirmed())
                    .param("passwordHash", row.passwordHash(), java.sql.Types.VARCHAR)
                    .param("sealVersion", row.sealVersion())
                    .param("seal", row.seal())
                    .param("id", row.id())
                    .param("expected", expectedSealVersion)
                    .update();
        } catch (DuplicateKeyException raced) {
            // Another transaction took the Google id at the same moment; this transaction is failed and must end.
            return GoogleUpdate.GOOGLE_ID_TAKEN;
        }
        if (updated == 1) {
            return GoogleUpdate.UPDATED;
        }
        boolean held = Boolean.TRUE.equals(jdbc.getObject()
                .sql("select exists (select 1 from account where google_id_fingerprint = :fingerprint and id <> :id)")
                .param("fingerprint", row.googleIdFingerprint(), java.sql.Types.BINARY)
                .param("id", row.id())
                .query(Boolean.class).single());
        return held ? GoogleUpdate.GOOGLE_ID_TAKEN : GoogleUpdate.STALE;
    }

    @Override
    public boolean updatePreferences(UUID id, String language, String theme, String firstRun) {
        return jdbc.getObject().sql("update account set language = coalesce(:language, language),"
                        + " theme = coalesce(:theme, theme), first_run = coalesce(:firstRun, first_run), updated_at = now()"
                        + " where id = :id")
                .param("language", language, java.sql.Types.VARCHAR)
                .param("theme", theme, java.sql.Types.VARCHAR)
                .param("firstRun", firstRun, java.sql.Types.VARCHAR)
                .param("id", id)
                .update() == 1;
    }

    @Override
    public boolean updateTerms(UUID id, String termsVersion, Instant acceptedAt) {
        return jdbc.getObject().sql("update account set terms_version = :termsVersion,"
                        + " terms_accepted_at = :acceptedAt, updated_at = now()"
                        + " where id = :id and terms_version <> :termsVersion")
                .param("termsVersion", termsVersion)
                .param("acceptedAt", OffsetDateTime.ofInstant(acceptedAt, ZoneOffset.UTC))
                .param("id", id)
                .update() == 1;
    }

    @Override
    public boolean updateDeleting(AccountRow row, int expectedSealVersion) {
        return jdbc.getObject().sql("update account set state = :state,"
                        + " google_id_fingerprint = :googleIdFingerprint, username_fingerprint = :usernameFingerprint,"
                        + " email_fingerprint = :emailFingerprint, seal_version = :sealVersion, seal = :seal,"
                        + " updated_at = now() where id = :id and seal_version = :expected")
                .param("state", row.state())
                .param("googleIdFingerprint", row.googleIdFingerprint(), java.sql.Types.BINARY)
                .param("usernameFingerprint", row.usernameFingerprint())
                .param("emailFingerprint", row.emailFingerprint())
                .param("sealVersion", row.sealVersion())
                .param("seal", row.seal())
                .param("id", row.id())
                .param("expected", expectedSealVersion)
                .update() == 1;
    }

    @Override
    public List<AccountRow> findByIds(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.getObject().sql(COLUMNS + "where id in (:ids)").param("ids", ids).query(JdbcAccountStore::row).list();
    }

    @Override
    public List<AccountRow> findByTier(String tier) {
        return jdbc.getObject().sql(COLUMNS + "where tier = :tier order by created_at, id").param("tier", tier)
                .query(JdbcAccountStore::row).list();
    }

    @Override
    public void lockTiers() {
        jdbc.getObject().sql("select pg_advisory_xact_lock(:space, :lock)")
                .param("space", TIER_LOCK_SPACE).param("lock", TIER_LOCK)
                .query((rs, n) -> 1).list();
    }

    @Override
    public boolean updateTier(AccountRow row, int expectedSealVersion) {
        return jdbc.getObject().sql("update account set tier = :tier, seal_version = :sealVersion, seal = :seal,"
                        + " updated_at = now() where id = :id and seal_version = :expected")
                .param("tier", row.tier())
                .param("sealVersion", row.sealVersion())
                .param("seal", row.seal())
                .param("id", row.id())
                .param("expected", expectedSealVersion)
                .update() == 1;
    }

    @Override
    public List<ListedAccountRow> page(UUID id, String tier, String state, int offset, int limit) {
        return matching(FIELDS + ", created_at" + MATCHING
                        + " order by created_at desc, id desc limit :limit offset :offset", id, tier, state)
                .param("limit", limit)
                .param("offset", offset)
                .query((rs, n) -> new ListedAccountRow(row(rs, n),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    @Override
    public long count(UUID id, String tier, String state) {
        Long count = matching("select count(*)" + MATCHING, id, tier, state).query(Long.class).single();
        return count == null ? 0 : count;
    }

    private JdbcClient.StatementSpec matching(String sql, UUID id, String tier, String state) {
        return jdbc.getObject().sql(sql)
                .param("id", id, java.sql.Types.OTHER)
                .param("tier", tier, java.sql.Types.VARCHAR)
                .param("state", state, java.sql.Types.VARCHAR);
    }

    @Override
    public Optional<UUID> highestId() {
        // PostgreSQL has no max(uuid); the primary key's index serves this.
        return jdbc.getObject().sql("select id from account order by id desc limit 1")
                .query((rs, n) -> rs.getObject("id", UUID.class)).optional();
    }

    @Override
    public long countRecipients(UUID upTo) {
        Long count = jdbc.getObject().sql("select count(*) from account where " + RECIPIENTS)
                .param("upTo", upTo).query(Long.class).single();
        return count == null ? 0 : count;
    }

    @Override
    public List<AccountRow> recipientsAfter(UUID after, UUID upTo, int limit) {
        return jdbc.getObject().sql(COLUMNS + "where (cast(:after as uuid) is null or id > :after) and " + RECIPIENTS
                        + " order by id limit :limit")
                .param("after", after, java.sql.Types.OTHER)
                .param("upTo", upTo)
                .param("limit", limit)
                .query(JdbcAccountStore::row).list();
    }

    @Override
    public boolean delete(UUID id) {
        return jdbc.getObject().sql("delete from account where id = :id").param("id", id).update() == 1;
    }

    private static AccountRow row(ResultSet rs, int rowNumber) throws SQLException {
        return new AccountRow(rs.getObject("id", UUID.class), rs.getString("tier"), rs.getString("state"),
                rs.getBoolean("confirmed"), rs.getBytes("google_id"), rs.getBytes("google_id_fingerprint"),
                rs.getBytes("email"), rs.getBytes("email_fingerprint"), rs.getBytes("username"),
                rs.getBytes("username_fingerprint"), rs.getString("password_hash"), rs.getString("terms_version"),
                rs.getObject("terms_accepted_at", OffsetDateTime.class).toInstant(), rs.getInt("seal_version"),
                rs.getBytes("seal"), rs.getString("language"), rs.getString("theme"), rs.getString("first_run"));
    }
}
