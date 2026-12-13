package io.github.gmshield.materials.service;

import java.util.List;
import java.util.function.IntFunction;

/**
 * The section a passage belongs to (internal contract 1.39.0), as a run of its version's ordinals: what a passage read
 * by id lacks when its stat block or chapter part was cut into several passages (a page, a heading and a size each end
 * one).
 *
 * <p>A run of a path is the neighbouring passages around the passage, contiguous by ordinal with no gap, whose section
 * path starts with that path (its titles compared as they are stored). The section is the run of the <em>largest</em>
 * path that encloses the passage (its own path, then its parent, and so on up to its first title) whose whole run is at
 * most {@value #MAX_TEXT} code points of text. So "Troll › Actions" answers the whole "Troll", while a chapter of three
 * hundred monsters, far over the limit, is never chosen, and a spell among hundreds answers itself. The empty path is
 * not an enclosing path: it is the whole file. When even the run of the passage's own path is over the limit, the
 * section is the passage with its nearest neighbours of that path (the one before it first) while they fit, still
 * contiguous. A passage with an empty path is its own section.
 *
 * <p>The read is bounded: nothing further than {@value #REACH} ordinals from the passage is looked at, and a run that
 * gets that far is taken as over the limit, whatever its text. The walk starts at the passage's own path and stops at the
 * first path over the limit (a parent's run holds its child's), so of a whole chapter only the few passages that pass
 * the limit are opened.
 */
final class SectionRun {

    /** The most text of a section, in code points. */
    static final int MAX_TEXT = 8_000;
    /** How many ordinals before and after a passage its section may reach. */
    static final int REACH = 32;
    /** The walk's two directions: towards the passages before, then towards those after. */
    private static final int[] STEPS = {-1, 1};

    /** A passage as the rule reads it: its section path, outermost first, and its text's length in code points. */
    interface Piece {
        List<String> path();

        int length();
    }

    /** The first and the last ordinal of a section, both in it. */
    record Range(int first, int last) {
    }

    private final int ordinal;
    private final IntFunction<? extends Piece> pieces;
    private final List<String> path;
    private final int length;

    private SectionRun(int ordinal, IntFunction<? extends Piece> pieces) {
        this.ordinal = ordinal;
        this.pieces = pieces;
        Piece own = pieces.apply(ordinal);
        this.path = own.path();
        this.length = own.length();
    }

    /**
     * The section of the passage at {@code ordinal}; {@code pieces} answers a passage of its version by ordinal, null
     * where there is none, and is asked for nothing further than {@value #REACH} from it.
     */
    static Range of(int ordinal, IntFunction<? extends Piece> pieces) {
        return new SectionRun(ordinal, pieces).section();
    }

    private Range section() {
        Range chosen = null;
        for (int depth = path.size(); depth > 0; depth--) {
            Range run = whole(path.subList(0, depth));
            if (run == null) {
                break;
            }
            chosen = run;
        }
        if (chosen != null) {
            return chosen;
        }
        return path.isEmpty() ? new Range(ordinal, ordinal) : nearest();
    }

    /** The whole run of {@code prefix} around the passage; null when it is over the text limit or gets to the reach. */
    private Range whole(List<String> prefix) {
        int total = length;
        int[] ends = {ordinal, ordinal};
        for (int side = 0; side < STEPS.length; side++) {
            Piece next = within(ends[side] + STEPS[side], prefix);
            while (next != null) {
                ends[side] += STEPS[side];
                total += next.length();
                if (total > MAX_TEXT || Math.abs(ends[side] - ordinal) == REACH) {
                    return null;
                }
                next = within(ends[side] + STEPS[side], prefix);
            }
        }
        return total > MAX_TEXT ? null : new Range(ends[0], ends[1]);
    }

    /** The passage with its nearest neighbours of its own path while they fit, as the class says. */
    private Range nearest() {
        int total = length;
        int[] ends = {ordinal, ordinal};
        boolean[] open = {true, true};
        while (open[0] || open[1]) {
            int side = open[0] && (!open[1] || ordinal - ends[0] <= ends[1] - ordinal) ? 0 : 1;
            Piece next = within(ends[side] + STEPS[side], path);
            if (next != null && total + next.length() <= MAX_TEXT) {
                ends[side] += STEPS[side];
                total += next.length();
            } else {
                open[side] = false;
            }
        }
        return new Range(ends[0], ends[1]);
    }

    /** The passage at {@code at} when it is within the reach and its path starts with {@code prefix}, else null. */
    private Piece within(int at, List<String> prefix) {
        if (at < 0 || Math.abs(at - ordinal) > REACH) {
            return null;
        }
        Piece piece = pieces.apply(at);
        if (piece == null) {
            return null;
        }
        List<String> of = piece.path();
        return of.size() >= prefix.size() && of.subList(0, prefix.size()).equals(prefix) ? piece : null;
    }
}
