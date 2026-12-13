package io.github.gmshield.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The section a passage belongs to ({@link SectionRun}), over the shapes of section path the two ingestion pipelines
 * wrote for a monster's entry (a chapter, its monster and its stat block's headings; or, from an older pipeline, the
 * monster and the heading alone), and its bounds. Texts are made-up lengths: the rule reads nothing else of them.
 */
class SectionRunTest {

    private static final String CHAPTER = "Monsters A–Z";

    /** A made-up passage: its path and its text's length. */
    private record Cut(List<String> path, int length) implements SectionRun.Piece {
    }

    /** A made-up version: its passages by ordinal (null for a gap), and which ordinals were looked at. */
    private static final class Version {
        private final List<Cut> cuts = new ArrayList<>();
        private final Set<Integer> opened = new HashSet<>();

        /** Adds a passage of {@code length}, its path written with {@code ›}; answers its ordinal. */
        int add(int length, String path) {
            cuts.add(new Cut(path.isEmpty() ? List.of() : Arrays.asList(path.split(" › ")), length));
            return cuts.size() - 1;
        }

        int gap() {
            cuts.add(null);
            return cuts.size() - 1;
        }

        /** {@code count} entries of two passages each under {@code parent} (none for empty), {@code length} each. */
        Version filled(String parent, String name, int count, int length) {
            for (int entry = 0; entry < count; entry++) {
                String path = (parent.isEmpty() ? "" : parent + " › ") + name + " " + entry;
                add(length, path);
                add(length, path + " › Actions");
            }
            return this;
        }

        SectionRun.Range section(int ordinal) {
            return SectionRun.of(ordinal, at -> {
                opened.add(at);
                return at < cuts.size() ? cuts.get(at) : null;
            });
        }
    }

    private static SectionRun.Range range(int first, int last) {
        return new SectionRun.Range(first, last);
    }

    @Test
    void aStatBlocksActionsAnswerTheWholeMonsterAndNeverItsChapter() {
        Version book = new Version().filled(CHAPTER, "Beast", 40, 900);
        int troll = book.add(700, CHAPTER + " › Troll");
        int skills = book.add(200, CHAPTER + " › Troll");
        int traits = book.add(500, CHAPTER + " › Troll › Traits");
        int actions = book.add(600, CHAPTER + " › Troll › Actions");
        book.filled(CHAPTER, "Wight", 40, 900);

        for (int hit : new int[] {troll, skills, traits, actions}) {
            assertThat(book.section(hit)).as("from %s", hit).isEqualTo(range(troll, actions));
        }
        // Of the chapter of 160 passages, only the few that pass the limit were opened.
        assertThat(book.opened).hasSizeLessThan(25);
    }

    @Test
    void aHeadingThatReplacedTheMonstersOwnNameAnswersTheGroupsWholeEntry() {
        Version book = new Version().filled(CHAPTER, "Beast", 20, 900);
        int mummies = book.add(900, CHAPTER + " › Mummies");
        int actions = book.add(600, CHAPTER + " › Mummies › Actions");
        int lord = book.add(1200, CHAPTER + " › Mummies › Mummy Lord");
        int lordActions = book.add(1500, CHAPTER + " › Mummies › Mummy Lord › Actions");
        book.filled(CHAPTER, "Naga", 20, 900);

        assertThat(book.section(actions)).isEqualTo(range(mummies, lordActions));
        assertThat(book.section(lordActions)).isEqualTo(range(mummies, lordActions));
        assertThat(book.section(lord)).isEqualTo(range(mummies, lordActions));
    }

    @Test
    void aGroupOverTheLimitAnswersTheMonsterAloneWhenItsNameIsInThePath() {
        Version book = new Version();
        book.add(3000, CHAPTER + " › Dragons › Young Dragon");
        book.add(3000, CHAPTER + " › Dragons › Young Dragon › Actions");
        int adult = book.add(3000, CHAPTER + " › Dragons › Adult Dragon");
        int actions = book.add(3000, CHAPTER + " › Dragons › Adult Dragon › Actions");

        assertThat(book.section(actions)).isEqualTo(range(adult, actions));
    }

    @Test
    void theShorterPathsOfAnOlderPipelineAnswerTheWholeMonsterToo() {
        Version book = new Version().filled("", "Beast", 20, 900);
        int troll = book.add(700, "Troll");
        int traits = book.add(500, "Troll › Traits");
        int trollActions = book.add(600, "Troll › Actions");
        int ettin = book.add(800, "Ettin › Ettin");
        int ettinActions = book.add(400, "Ettin › Actions");
        int mummies = book.add(900, "Mummies › Mummy");
        int mummyActions = book.add(600, "Mummies › Actions");
        book.filled("", "Wight", 20, 900);

        // A single title: its own path is the largest, since the whole file encloses nothing.
        assertThat(book.section(troll)).isEqualTo(range(troll, trollActions));
        assertThat(book.section(traits)).isEqualTo(range(troll, trollActions));
        assertThat(book.section(ettin)).isEqualTo(range(ettin, ettinActions));
        assertThat(book.section(mummyActions)).isEqualTo(range(mummies, mummyActions));
    }

    @Test
    void aSpellAmongHundredsAnswersItselfAndASmallChapterAnswersWhole() {
        Version book = new Version();
        for (int spell = 0; spell < 300; spell++) {
            book.add(700, "Spells › Spell " + spell);
        }
        assertThat(book.section(150)).isEqualTo(range(150, 150));
        assertThat(book.section(0)).isEqualTo(range(0, 0));
        assertThat(book.section(299)).isEqualTo(range(299, 299));

        Version small = new Version();
        small.add(1000, "Credits");
        small.add(2000, "House rules › Rest");
        small.add(2000, "House rules › Death");
        small.add(1000, "Index");
        assertThat(small.section(2)).isEqualTo(range(1, 2));
    }

    @Test
    void theLimitIsTheWholeRunsText() {
        Version fits = new Version();
        fits.add(4000, "Troll");
        fits.add(4000, "Troll › Actions");
        assertThat(fits.section(1)).isEqualTo(range(0, 1));

        Version over = new Version();
        over.add(4000, "Troll");
        over.add(4001, "Troll › Actions");
        assertThat(over.section(1)).isEqualTo(range(1, 1));
    }

    @Test
    void aPathOverTheLimitAnswersThePassageWithItsNearestNeighboursOfThatPath() {
        Version book = new Version();
        for (int part = 0; part < 12; part++) {
            book.add(1500, "Combat");
        }
        // 5 of 1500 fit: the passage, one before, one after, one before, one after.
        assertThat(book.section(6)).isEqualTo(range(4, 8));
        assertThat(book.section(0)).isEqualTo(range(0, 4));
        assertThat(book.section(11)).isEqualTo(range(7, 11));

        // A neighbour too long for what is left closes its side only, and the answer stays contiguous.
        Version uneven = new Version();
        uneven.add(1000, "Combat");
        uneven.add(7000, "Combat");
        uneven.add(1500, "Combat");
        uneven.add(1500, "Combat");
        uneven.add(1500, "Combat › Cover");
        assertThat(uneven.section(2)).isEqualTo(range(2, 4));
        // A passage longer than a whole section is its own.
        Version huge = new Version();
        huge.add(100, "Table");
        huge.add(16_384, "Table");
        assertThat(huge.section(1)).isEqualTo(range(1, 1));
    }

    @Test
    void aPassageWithNoPathAndAGapEndARun() {
        Version book = new Version();
        book.add(100, "");
        int bare = book.add(100, "");
        book.add(100, "");
        int before = book.add(100, "Troll");
        book.gap();
        int after = book.add(100, "Troll");
        book.add(100, "Ogre");
        int again = book.add(100, "Troll");

        assertThat(book.section(bare)).isEqualTo(range(bare, bare));
        assertThat(book.section(before)).isEqualTo(range(before, before));
        assertThat(book.section(after)).isEqualTo(range(after, after));
        assertThat(book.section(again)).isEqualTo(range(again, again));
    }

    @Test
    void nothingFurtherThanTheReachIsLookedAt() {
        Version book = new Version();
        for (int entry = 0; entry < 200; entry++) {
            book.add(10, "Glossary › Term " + entry);
        }
        assertThat(book.section(100)).isEqualTo(range(100, 100));
        assertThat(book.opened).allMatch(at -> Math.abs(at - 100) <= SectionRun.REACH);

        // A path with more passages than the reach is taken as over the limit: its nearest ones are answered.
        Version lengthy = new Version();
        for (int part = 0; part < 200; part++) {
            lengthy.add(10, "Glossary");
        }
        assertThat(lengthy.section(100)).isEqualTo(range(100 - SectionRun.REACH, 100 + SectionRun.REACH));
        assertThat(lengthy.opened).allMatch(at -> Math.abs(at - 100) <= SectionRun.REACH);
    }
}
