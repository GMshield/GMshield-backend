package io.github.gmshield.exports.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@link DataExportStore} through {@link JdbcClient}, over the application's data source: inside a transaction a
 * statement takes part in it, as {@code library.data.JdbcDeletionStore} does; outside one (the sweep's lists) it runs
 * on its own. The client is looked up on first use, so the unit tests, which start without a database, can still create
 * the application.
 */
@Repository
class JdbcDataExportStore implements DataExportStore {

    private static final String COLUMNS = "select id, owner_id, state, language, file_id, size_bytes, piece_count,"
            + " requested_at, ready_at, expires_at from data_export ";

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcDataExportStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<DataExportRow> find(UUID ownerId) {
        return jdbc.getObject().sql(COLUMNS + "where owner_id = :owner").param("owner", ownerId)
                .query(JdbcDataExportStore::row).optional();
    }

    @Override
    public boolean insert(DataExportRow row) {
        return jdbc.getObject().sql("insert into data_export (id, owner_id, state, language, file_id, size_bytes,"
                        + " piece_count, requested_at, ready_at, expires_at) values (:id, :owner, :state, :language,"
                        + " :fileId, :size, :pieces, :requestedAt, :readyAt, :expiresAt)"
                        + " on conflict (owner_id) do nothing")
                .param("id", row.id()).param("owner", row.ownerId()).param("state", row.state())
                .param("language", row.language()).param("fileId", row.fileId(), Types.OTHER)
                .param("size", row.sizeBytes(), Types.BIGINT).param("pieces", row.pieceCount(), Types.INTEGER)
                .param("requestedAt", time(row.requestedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("readyAt", time(row.readyAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("expiresAt", time(row.expiresAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .update() == 1;
    }

    @Override
    public boolean delete(UUID ownerId, UUID id) {
        return jdbc.getObject().sql("delete from data_export where id = :id and owner_id = :owner").param("id", id)
                .param("owner", ownerId).update() == 1;
    }

    @Override
    public boolean startFile(UUID ownerId, UUID id, UUID fileId) {
        return jdbc.getObject().sql("update data_export set file_id = :fileId where id = :id and owner_id = :owner"
                        + " and state = 'preparing'")
                .param("fileId", fileId).param("id", id).param("owner", ownerId).update() == 1;
    }

    @Override
    public boolean ready(UUID ownerId, UUID id, UUID fileId, long sizeBytes, int pieceCount, Instant at) {
        return jdbc.getObject().sql("update data_export set state = 'ready', size_bytes = :size, piece_count = :pieces,"
                        + " ready_at = :at where id = :id and owner_id = :owner and state = 'preparing'"
                        + " and file_id = :fileId")
                .param("size", sizeBytes).param("pieces", pieceCount)
                .param("at", time(at), Types.TIMESTAMP_WITH_TIMEZONE).param("id", id).param("owner", ownerId)
                .param("fileId", fileId).update() == 1;
    }

    @Override
    public boolean failed(UUID ownerId, UUID id) {
        return jdbc.getObject().sql("update data_export set state = 'failed', file_id = null where id = :id"
                        + " and owner_id = :owner and state = 'preparing'")
                .param("id", id).param("owner", ownerId).update() == 1;
    }

    @Override
    public List<DataExportRow> preparing(int limit) {
        return jdbc.getObject().sql(COLUMNS + "where state = 'preparing' order by requested_at, id limit :limit")
                .param("limit", limit).query(JdbcDataExportStore::row).list();
    }

    @Override
    public List<DataExportRow> expired(Instant now, int limit) {
        return jdbc.getObject().sql(COLUMNS + "where expires_at <= :now order by expires_at, id limit :limit")
                .param("now", time(now), Types.TIMESTAMP_WITH_TIMEZONE).param("limit", limit)
                .query(JdbcDataExportStore::row).list();
    }

    private static DataExportRow row(ResultSet rs, int rowNumber) throws SQLException {
        long size = rs.getLong("size_bytes");
        Long sizeBytes = rs.wasNull() ? null : size;
        int pieces = rs.getInt("piece_count");
        Integer pieceCount = rs.wasNull() ? null : pieces;
        return new DataExportRow(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getString("state"), rs.getString("language"), rs.getObject("file_id", UUID.class), sizeBytes,
                pieceCount, instant(rs, "requested_at"), instant(rs, "ready_at"), instant(rs, "expires_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime time(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
