package vhdeckopt.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AutoCapTest {
    @Test
    void theDeckMayAddWhatTheGearLeavesUnderTheLimit() {
        // Limit 80%, 30% worn in total, 10% of that from the equipped deck: gear gives 20%, so 60% is left.
        AutoCap cap = new AutoCap(0.8, 0.3, 0.1);
        assertEquals(0.2, cap.fromGear(), 1.0e-9);
        assertEquals(0.6, cap.left(), 1.0e-9);
    }

    @Test
    void neverBelowZeroWhenGearIsAlreadyPastTheLimit() {
        assertEquals(0.0, new AutoCap(0.5, 0.7, 0.0).left(), 1.0e-9);
    }

    @Test
    void aTypedCapWinsOverTheAutomaticOne() {
        assertEquals(0.25, AutoCap.capFor(0.25, new AutoCap(0.8, 0.0, 0.0)), 1.0e-9);
        assertEquals(0.8, AutoCap.capFor(null, new AutoCap(0.8, 0.0, 0.0)), 1.0e-9);
        assertTrue(Double.isNaN(AutoCap.capFor(null, null)), "no cap at all");
    }
}
