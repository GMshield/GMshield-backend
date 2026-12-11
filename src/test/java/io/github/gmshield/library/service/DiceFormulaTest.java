package io.github.gmshield.library.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Story 6.4: the backend reads a formula exactly as the frontend's {@code src/dice.ts} does (Story 6.3). The formulas
 * read and refused are {@code test/dice.test.ts}'s matrix, and a roll's results must be its dice in order, each within
 * its die's range.
 */
class DiceFormulaTest {

    @ParameterizedTest(name = "reads {0} as {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "d20|1d20", "2d6+3|2d6+3", "1d8-2|1d8-2", "\" 2D6 + 3 \"|2d6+3", "1d8+2d6-1|1d8+2d6-1", "4d6-1|4d6-1",
        "1d8+2d6+3|1d8+2d6+3", "d100|1d100", "100d6|100d6", "1d6+1000|1d6+1000", "1d6+0|1d6+0", "3+1d6|3+1d6",
        "2d6-1d4|2d6-1d4", "60d6+40d4|60d6+40d4", "1d6+2+3|1d6+2+3",
        // Contract 1.94.0: any die from d2 to d1000, and a long formula.
        "d2|1d2", "d3|1d3", "3d3+1|3d3+1", "1d7|1d7", "2d30|2d30", "1d1000|1d1000",
        "2d12+5+4d6+1d8+1d6|2d12+5+4d6+1d8+1d6", "\" 2D12 + 5 + 4d6 + 1d8 + 1d6 \"|2d12+5+4d6+1d8+1d6",
        // Contract 1.94.0: multiplication, before addition and subtraction.
        "2d6*3|2d6*3", "3*2d6|3*2d6", "d8*2+3|1d8*2+3", "1d4*1d6|1d4*1d6", "2d6*3*2-1d4*2+5|2d6*3*2-1d4*2+5",
        "\" 2D6 * 3 + 1 \"|2d6*3+1", "2d6*0|2d6*0", "3*4+1d6|3*4+1d6", "100d1000*1000*10|100d1000*1000*10"})
    void readsWhatTheFrontendReads(String text, String normalised) {
        assertThat(DiceFormula.parse(text)).hasValueSatisfying(formula -> assertThat(formula.text()).isEqualTo(normalised));
    }

    @Test
    void readsTabsAndLineBreaksAtEitherEndAndAroundASign() {
        assertThat(DiceFormula.parse("\t1d12\n").orElseThrow().text()).isEqualTo("1d12");
        assertThat(DiceFormula.parse("\t2d6\n-\t1 ").orElseThrow().text()).isEqualTo("2d6-1");
        assertThat(DiceFormula.parse("\t2d6\n*\t3 ").orElseThrow().text()).isEqualTo("2d6*3");
        // JavaScript's \s includes the no-break space and U+FEFF, not U+0085.
        assertThat(DiceFormula.parse("\u00A02d6\uFEFF+\u20033\u3000").orElseThrow().text()).isEqualTo("2d6+3");
        assertThat(DiceFormula.parse("2d6\u0085")).isEmpty();
    }

    @ParameterizedTest(name = "refuses {0}")
    @ValueSource(strings = {"1d1", "1d0", "1d1001", "1d03", "abc", "", "   ", "60d6+41d4", "101d6", "0d6", "+2d6", "-2d6", "2d6+", "3",
        "3+4", "2d", "d", "2d6++3", "2d6+3d", "2d6*", "*2d6", "2d6**3", "2d6*+3", "2d6*-3", "3*4",
        "2d6x3", "2d6\u00D73", "2d6/2", "(2d6+3)*2", "2d6*1001", "2d6* 1 0", "100d1000*1000*11", "1d6+1000*1000*1000",
        "1d6+1000*1000*500+1000*1000*500", "2d6+1001", "02d6", "2d06", "2d6+03", "1d20d6", "2x6", "1e2d6",
        "2d6 3", "\uFF11d6", "1d10 0", "1 2d6", "2d6+1 0", "1 d12", "1d 12", "\t1 d 12\n", "2 d6", "2d 6+3"})
    void refusesWhatTheFrontendRefuses(String text) {
        assertThat(DiceFormula.parse(text)).isEmpty();
    }

    @Test
    void refusesNoFormula() {
        assertThat(DiceFormula.parse(null)).isEmpty();
    }

    @Test
    void keepsEachTermWithItsSignAndKind() {
        assertThat(DiceFormula.parse("1d8+2d6-1").orElseThrow().terms()).containsExactly(
                new DiceFormula.Term(1, List.of(DiceFormula.Factor.dice(1, 8))),
                new DiceFormula.Term(1, List.of(DiceFormula.Factor.dice(2, 6))),
                new DiceFormula.Term(-1, List.of(DiceFormula.Factor.number(1))));
    }

    @Test
    void keepsTheFactorsOfAProductTogetherInTheirTerm() {
        assertThat(DiceFormula.parse("2d6*3-2*1d4+5").orElseThrow().terms()).containsExactly(
                new DiceFormula.Term(1, List.of(DiceFormula.Factor.dice(2, 6), DiceFormula.Factor.number(3))),
                new DiceFormula.Term(-1, List.of(DiceFormula.Factor.number(2), DiceFormula.Factor.dice(1, 4))),
                new DiceFormula.Term(1, List.of(DiceFormula.Factor.number(5))));
        assertThat(DiceFormula.MAX_TOTAL).isEqualTo(1_000_000_000L);
    }

    @Test
    void multipliesBeforeItAdds() {
        // 2d6 = 4 + 5 = 9, times 3 = 27.
        assertThat(total("2d6*3", 4, 5)).hasValue(27L);
        assertThat(total("3*2d6", 4, 5)).hasValue(27L);
        // 1d8 = 5, times 2 = 10, plus 3 = 13: not (5 + 3) * 2.
        assertThat(total("1d8*2+3", 5)).hasValue(13L);
        assertThat(total("3+1d8*2", 5)).hasValue(13L);
        assertThat(total("1d4*1d6", 3, 5)).hasValue(15L);
        assertThat(total("2d6*3*2-1d4*2+5", 4, 5, 4)).hasValue(51L);
        assertThat(total("2d6*0+1", 4, 5)).hasValue(1L);
        // The dice are still checked one by one, each within its own group.
        assertThat(total("1d4*1d6", 5, 3)).isEmpty();
        assertThat(total("2d6*3", 4)).isEmpty();
        // The largest formula allowed stays exact.
        assertThat(DiceFormula.parse("100d1000*1000*10").orElseThrow().total(IntStream.range(0, 100).boxed()
                .map(i -> 1000).toList())).hasValue(1_000_000_000L);
    }

    @Test
    void theResultsAreTheDiceInOrderEachWithinItsRangeAndTheTotalIsComputed() {
        assertThat(total("2d6+3", 4, 5)).hasValue(12L);
        assertThat(total("1d8-2", 1)).hasValue(-1L);
        assertThat(total("1d8+2d6-1", 8, 6, 1)).hasValue(14L);
        assertThat(total("2d6-1d4", 6, 6, 4)).hasValue(8L);
        assertThat(total("3+1d6", 6)).hasValue(9L);
        // The spec's rows: too high, too many, too few.
        assertThat(total("1d6", 7)).isEmpty();
        assertThat(total("1d6", 3, 4)).isEmpty();
        assertThat(total("2d6-1d4", 6, 6)).isEmpty();
        // The order matters: the d4 group comes second.
        assertThat(total("1d4+1d20", 20, 4)).isEmpty();
        assertThat(total("1d4+1d20", 4, 20)).hasValue(24L);
        assertThat(total("1d6", 0)).isEmpty();
        assertThat(total("1d6")).isEmpty();
        assertThat(DiceFormula.parse("1d6").orElseThrow().total(null)).isEmpty();
        assertThat(DiceFormula.parse("2d6").orElseThrow().total(Arrays.asList(1, null))).isEmpty();
    }

    @Test
    void everyFaceOfEveryDieIsAcceptedAndNothingOutsideItsRange() {
        assertThat(List.of(DiceFormula.MIN_SIDES, DiceFormula.MAX_SIDES)).containsExactly(2, 1000);
        for (int sides : List.of(2, 3, 4, 6, 7, 8, 10, 12, 20, 30, 100, 1000)) {
            DiceFormula formula = DiceFormula.parse("1d" + sides).orElseThrow();
            IntStream.rangeClosed(1, sides).forEach(face -> assertThat(formula.total(List.of(face))).hasValue((long) face));
            assertThat(formula.total(List.of(sides + 1))).isEmpty();
            assertThat(formula.total(List.of(-1))).isEmpty();
        }
    }

    @Test
    void aLongFormulaTakesItsDiceGroupByGroup() {
        assertThat(total("2d12+5+4d6+1d8+1d6", 7, 3, 1, 4, 6, 2, 5, 2)).hasValue(35L);
        // The third die belongs to the d6 group: a 7 there is out of range.
        assertThat(total("2d12+5+4d6+1d8+1d6", 7, 3, 7, 4, 6, 2, 5, 2)).isEmpty();
        assertThat(total("2d2+3d3", 1, 2, 1, 2, 3)).hasValue(9L);
        assertThat(total("2d2+3d3", 1, 3, 1, 2, 3)).isEmpty();
    }

    @Test
    void aHundredDiceAreAccepted() {
        assertThat(DiceFormula.parse("100d100").orElseThrow().total(IntStream.range(0, 100).boxed().map(i -> 100)
                .toList())).hasValue(10_000L);
    }

    private static java.util.Optional<Long> total(String formula, Integer... results) {
        return DiceFormula.parse(formula).orElseThrow().total(List.of(results));
    }
}
