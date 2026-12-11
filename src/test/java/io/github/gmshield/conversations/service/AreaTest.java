package io.github.gmshield.conversations.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * The areas' words against the column that stores them. The unit tests keep conversations in memory, where no width
 * applies: {@code character-creation} (18 characters) was refused by V30's {@code varchar(16)} only on PostgreSQL
 * (V75 widened it). This reads the width from the migrations, so a longer word fails here first.
 */
class AreaTest {

    private static final Pattern AREA_COLUMN = Pattern.compile("column\\s+area\\s+(?:type\\s+)?varchar\\((\\d+)\\)");

    @ParameterizedTest
    @EnumSource(Area.class)
    void anAreasWordFitsTheColumnThatStoresIt(Area area) throws IOException {
        assertThat(area.word().length()).isBetween(1, areaColumnWidth());
    }

    @ParameterizedTest
    @EnumSource(Area.class)
    void anAreaIsFoundByItsWordAndByNoOtherSpelling(Area area) {
        assertThat(Area.of(area.word())).contains(area);
        assertThat(Area.of(area.word().toUpperCase())).isEmpty();
    }

    @Test
    void theWidthReadIsTheOneOfTheNewestMigrationThatSetsIt() throws IOException {
        assertThat(areaColumnWidth()).isEqualTo(32);
    }

    /** The width of {@code conversation.area} after every migration: the newest migration that declares it wins. */
    private static int areaColumnWidth() throws IOException {
        TreeMap<Integer, Integer> widths = new TreeMap<>();
        for (Resource migration : new PathMatchingResourcePatternResolver()
                .getResources("classpath:db/migration/V*__*.sql")) {
            String name = Objects.requireNonNull(migration.getFilename());
            Matcher declared = AREA_COLUMN.matcher(migration.getContentAsString(StandardCharsets.UTF_8));
            while (declared.find()) {
                widths.put(Integer.parseInt(name.substring(1, name.indexOf("__"))),
                        Integer.parseInt(declared.group(1)));
            }
        }
        assertThat(widths).isNotEmpty();
        return widths.lastEntry().getValue();
    }
}
