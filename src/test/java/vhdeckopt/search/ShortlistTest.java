package vhdeckopt.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ShortlistTest {
    private static Shortlist.Entry<String> e(String name, double score, int changes) {
        return new Shortlist.Entry<>(name, score, changes);
    }

    @Test
    void aMirrorImageOfYourDeckIsHiddenAndYourDeckIsTheBest() {
        Shortlist.Outcome<String> out = Shortlist.of(18.4, List.of(e("mirror", 18.4, 6), e("worse", 18.0, 2)), 5);
        assertTrue(out.currentIsBest());
        assertEquals(1, out.hiddenTies(), "the mirror counts as an equal layout; the worse one is just dropped");
    }

    @Test
    void ofEqualLayoutsTheOneWithFewestMovesIsKept() {
        Shortlist.Outcome<String> out = Shortlist.of(27.2,
            List.of(e("three moves", 29.1, 3), e("two moves", 29.1, 2), e("eight moves", 28.1, 8)), 5);
        assertEquals(List.of("two moves", "eight moves"), out.better());
        assertEquals(1, out.hiddenTies());
    }

    @Test
    void theDeckItselfIsNeverListed() {
        Shortlist.Outcome<String> out = Shortlist.of(10.0, List.of(e("as it is", 10.0, 0), e("better", 11.0, 1)), 5);
        assertEquals(List.of("better"), out.better());
        assertEquals(0, out.hiddenTies());
    }

    @Test
    void keepsAtMostTheMaximum() {
        Shortlist.Outcome<String> out = Shortlist.of(0.0,
            List.of(e("a", 5.0, 1), e("b", 4.0, 1), e("c", 3.0, 1), e("d", 2.0, 1)), 2);
        assertEquals(List.of("a", "b"), out.better());
    }

    @Test
    void withNoBarToBeatTheBestLayoutsAreListedEvenIfLower() {
        // The deck as it is misses a target, so the panel passes minus infinity.
        Shortlist.Outcome<String> out = Shortlist.of(Double.NEGATIVE_INFINITY,
            List.of(e("meets the target", 15.0, 4), e("also meets it", 14.0, 5)), 5);
        assertEquals(List.of("meets the target", "also meets it"), out.better());
    }

    @Test
    void fillTopsUpWithTheClosestWorseLayouts() {
        Shortlist.Filled<String> out = Shortlist.fill(10.0, List.of(e("as it is", 10.0, 0), e("better", 11.0, 1),
            e("tie", 10.0, 4), e("close", 9.8, 2), e("close mirror", 9.8, 5), e("far", 7.0, 3), e("farther", 6.0, 3)), 3);
        assertEquals(List.of("better"), out.better());
        assertEquals(List.of("close", "far"), out.worse());
    }

    @Test
    void fillWithNothingBetterShowsTheNextBest() {
        Shortlist.Filled<String> out = Shortlist.fill(10.0, List.of(e("a", 9.0, 1), e("b", 8.0, 1)), 3);
        assertTrue(out.better().isEmpty());
        assertEquals(List.of("a", "b"), out.worse());
    }
}
