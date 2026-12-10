package io.github.gmshield.library.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A dice formula, read by the frontend's rules (Story 6.4): a Java copy of {@code src/dice.ts}'s grammar (Story 6.3)
 * and of each die's range, so the backend stores a roll only when the browser could have made it. It never draws a die.
 *
 * <p>The grammar: a sum of terms joined by {@code +} or {@code -}, each term a product of factors joined by {@code *},
 * such as "1d8+2d6+3", "4d6-1", "d20" or "2d6*3+1d4".
 * <ul>
 *   <li>A factor is a dice group {@code [N]dS} (an omitted N means 1) or a whole number. A term is one factor or
 *       several multiplied (contract 1.94.0); multiplication comes before addition and subtraction, and there are no
 *       parentheses. Terms come in any order and number; the first has no sign, and at least one dice group is
 *       needed.</li>
 *   <li>S is any whole number from 2 to 1000 (contract 1.94.0; until then one of 4, 6, 8, 10, 12, 20 or 100); N runs
 *       from 1 to 100 and a number from 0 to 1000, with at most 100 dice in all.</li>
 *   <li>The largest total the formula could reach (every die at its highest, every term added) is at most
 *       {@link #MAX_TOTAL}, one billion: a limit of size, so a product stays a whole number both sides compute
 *       exactly.</li>
 *   <li>Numbers have no leading zeros ("0" alone is a number).</li>
 *   <li>White space (JavaScript's {@code \s}) may stand only at either end and around a {@code +}, {@code -} or
 *       {@code *}, never inside a factor.</li>
 *   <li>{@code D} reads as {@code d}. The normalised form has no white space and writes the count ("1d20").</li>
 * </ul>
 */
final class DiceFormula {

    /** The fewest and the most sides of a die. The most is a limit of size, not of any game system. */
    static final int MIN_SIDES = 2;
    static final int MAX_SIDES = 1000;
    /** The most dice in one group, and in one formula. */
    static final int MAX_DICE = 100;
    /** The largest number written in a formula (added, subtracted or multiplied). */
    static final int MAX_MODIFIER = 1000;
    /** The largest total a formula may be able to reach: every die at its highest and every term added. */
    static final long MAX_TOTAL = 1_000_000_000L;

    /** A factor: a dice group (sides above 0) or a number (sides 0, {@code value} its number). */
    record Factor(int count, int sides, int value) {

        static Factor dice(int count, int sides) {
            return new Factor(count, sides, 0);
        }

        static Factor number(int value) {
            return new Factor(0, 0, value);
        }

        boolean dice() {
            return sides > 0;
        }

        /** The most it can be worth: every die at its highest, or the number. */
        long most() {
            return dice() ? (long) count * sides : value;
        }
    }

    /** A term: its sign, and its factors multiplied together (one factor when nothing is multiplied). */
    record Term(int sign, List<Factor> factors) {

        Term {
            factors = List.copyOf(factors);
        }
    }

    private final String text;
    private final List<Term> terms;

    private DiceFormula(String text, List<Term> terms) {
        this.text = text;
        this.terms = List.copyOf(terms);
    }

    /** The normalised text: no white space, the count written. */
    String text() {
        return text;
    }

    List<Term> terms() {
        return terms;
    }

    /** How many dice the formula rolls, in all its groups. */
    int diceCount() {
        return diceCount(terms);
    }

    private static int diceCount(List<Term> terms) {
        return terms.stream().flatMap(term -> term.factors().stream()).filter(Factor::dice).mapToInt(Factor::count)
                .sum();
    }

    /**
     * The total of a roll of this formula, when {@code results} are its dice in order: one result per die, group after
     * group, each within its die's range (1 to S). A dice group is worth the sum of its dice, a term the product of its
     * factors, and the total the terms added up, each with its sign. Empty when the results are not its dice.
     */
    Optional<Long> total(List<Integer> results) {
        if (results == null || results.size() != diceCount()) {
            return Optional.empty();
        }
        long total = 0;
        int next = 0;
        for (Term term : terms) {
            long product = 1;
            for (Factor factor : term.factors()) {
                if (!factor.dice()) {
                    product *= factor.value();
                    continue;
                }
                long sum = 0;
                for (int index = 0; index < factor.count(); index++) {
                    Integer result = results.get(next++);
                    if (result == null || result < 1 || result > factor.sides()) {
                        return Optional.empty();
                    }
                    sum += result;
                }
                product *= sum;
            }
            total += term.sign() * product;
        }
        return Optional.of(total);
    }

    /** The formula {@code source} reads as, or empty when it does not follow the grammar. */
    static Optional<DiceFormula> parse(String source) {
        if (source == null) {
            return Optional.empty();
        }
        String input = source.replace('D', 'd');
        List<Term> terms = new ArrayList<>();
        int sign = 1;
        List<Factor> factors = new ArrayList<>();
        int at = skipSpace(input, 0);
        while (true) {
            int[] end = new int[1];
            Factor factor = readFactor(input, at, end);
            if (factor == null) {
                return Optional.empty();
            }
            factors.add(factor);
            at = skipSpace(input, end[0]);
            char operator = at < input.length() ? input.charAt(at) : '\0';
            if (operator == '*') {
                at = skipSpace(input, at + 1);
                continue;
            }
            terms.add(new Term(sign, factors));
            if (at >= input.length()) {
                break;
            }
            if (operator != '+' && operator != '-') {
                return Optional.empty();
            }
            sign = operator == '-' ? -1 : 1;
            factors = new ArrayList<>();
            at = skipSpace(input, at + 1);
        }
        int dice = diceCount(terms);
        if (dice == 0 || dice > MAX_DICE || !withinTotal(terms)) {
            return Optional.empty();
        }
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < terms.size(); index++) {
            Term term = terms.get(index);
            if (index > 0) {
                text.append(term.sign() == 1 ? '+' : '-');
            }
            for (int place = 0; place < term.factors().size(); place++) {
                Factor factor = term.factors().get(place);
                if (place > 0) {
                    text.append('*');
                }
                text.append(factor.dice() ? factor.count() + "d" + factor.sides() : Integer.toString(factor.value()));
            }
        }
        return Optional.of(new DiceFormula(text.toString(), terms));
    }

    /**
     * Whether the formula's largest possible total is within {@link #MAX_TOTAL}. Each product is checked as it grows
     * (a factor is worth at most 100,000), so nothing here overflows.
     */
    private static boolean withinTotal(List<Term> terms) {
        long sum = 0;
        for (Term term : terms) {
            long product = 1;
            for (Factor factor : term.factors()) {
                product *= factor.most();
                if (product > MAX_TOTAL) {
                    return false;
                }
            }
            sum += product;
            if (sum > MAX_TOTAL) {
                return false;
            }
        }
        return true;
    }

    /** The factor written at {@code from} (no white space inside it), its end in {@code end[0]}; null when none reads. */
    private static Factor readFactor(String input, int from, int[] end) {
        int digitsEnd = skipDigits(input, from);
        String digits = input.substring(from, digitsEnd);
        if (digitsEnd >= input.length() || input.charAt(digitsEnd) != 'd') {
            Integer value = readNumber(digits, 0, MAX_MODIFIER);
            end[0] = digitsEnd;
            return value == null ? null : Factor.number(value);
        }
        int sidesEnd = skipDigits(input, digitsEnd + 1);
        Integer count = digits.isEmpty() ? Integer.valueOf(1) : readNumber(digits, 1, MAX_DICE);
        Integer sides = readNumber(input.substring(digitsEnd + 1, sidesEnd), MIN_SIDES, MAX_SIDES);
        end[0] = sidesEnd;
        return count == null || sides == null ? null : Factor.dice(count, sides);
    }

    /** A number written with no leading zero and within {@code min} and {@code max}, else null. */
    private static Integer readNumber(String digits, int min, int max) {
        if (digits.isEmpty() || digits.length() > Integer.toString(max).length()
                || (digits.length() > 1 && digits.charAt(0) == '0')) {
            return null;
        }
        int value = Integer.parseInt(digits);
        return value >= min && value <= max ? value : null;
    }

    private static int skipSpace(String input, int from) {
        int at = from;
        while (at < input.length() && isSpace(input.charAt(at))) {
            at++;
        }
        return at;
    }

    private static int skipDigits(String input, int from) {
        int at = from;
        while (at < input.length() && input.charAt(at) >= '0' && input.charAt(at) <= '9') {
            at++;
        }
        return at;
    }

    /**
     * JavaScript's {@code \s}: the tab, line feed, vertical tab, form feed, carriage return and space, the no-break
     * space, U+1680, U+2000 to U+200A, the line and paragraph separators, U+202F, U+205F, U+3000 and U+FEFF.
     */
    static boolean isSpace(char character) {
        return switch (character) {
            case '\t', '\n', '\u000B', '\f', '\r', ' ', '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F',
                 '\u3000', '\uFEFF' -> true;
            default -> character >= '\u2000' && character <= '\u200A';
        };
    }

    @Override
    public String toString() {
        return "DiceFormula[" + text + "]";
    }
}
