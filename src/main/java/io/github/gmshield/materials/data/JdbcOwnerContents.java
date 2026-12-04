package io.github.gmshield.materials.data;

import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@link OwnerContents} through {@link JdbcClient}, looked up on first use (the unit tests start without a database).
 * GMshield-pipeline's backup counts the sample library with the same two definitions (its manifest), so the restore
 * check compares like with like.
 */
@Repository
class JdbcOwnerContents implements OwnerContents {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcOwnerContents(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<SealedPassage> passagesAfter(UUID ownerId, UUID after, int limit) {
        JdbcClient.StatementSpec statement = after == null
                ? jdbc.getObject().sql("select id, text, place from passage where owner_id = :owner"
                        + " order by id limit :limit")
                : jdbc.getObject().sql("select id, text, place from passage where owner_id = :owner and id > :after"
                        + " order by id limit :limit").param("after", after);
        return statement.param("owner", ownerId).param("limit", limit)
                .query((rs, row) -> new SealedPassage(rs.getObject("id", UUID.class), rs.getBytes("text"),
                        rs.getBytes("place")))
                .list();
    }

    @Override
    public List<StoredFile> storedFiles(UUID ownerId) {
        return jdbc.getObject().sql("select file_id, piece_count from version_file where owner_id = :owner"
                        + " union all select id, piece_count from upload where owner_id = :owner and state = 'complete'"
                        + " order by 1")
                .param("owner", ownerId)
                .query((rs, row) -> new StoredFile(rs.getObject(1, UUID.class), rs.getInt(2)))
                .list();
    }
}
