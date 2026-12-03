package io.github.gmshield.limits.data;

import java.sql.Types;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@link SettingStore} through {@link JdbcClient}, looked up on first use as in {@link JdbcUsageStore}. */
@Repository
class JdbcSettingStore implements SettingStore {

    private final ObjectProvider<JdbcClient> jdbc;

    JdbcSettingStore(ObjectProvider<JdbcClient> jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<SettingRow> all() {
        return jdbc.getObject().sql("select name, value, version from setting")
                .query((rs, n) -> new SettingRow(rs.getString("name"), rs.getObject("value", Long.class),
                        rs.getLong("version")))
                .list();
    }

    @Override
    public boolean put(String name, Long value, long version) {
        String sql = version == 0
                ? "insert into setting (name, value, version) values (:name, :value, :version + 1) on conflict do nothing"
                : "update setting set value = :value, version = :version + 1 where name = :name and version = :version";
        return jdbc.getObject().sql(sql).param("name", name).param("value", value, Types.BIGINT)
                .param("version", version).update() == 1;
    }
}
