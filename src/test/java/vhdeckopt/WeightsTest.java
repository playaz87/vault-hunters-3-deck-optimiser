package vhdeckopt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class WeightsTest {
    @Test
    void anOldFileWithTheOldSixRunsSwitchesToAutomatic() {
        Weights old = new Weights();
        old.settingsVersion = 0;
        old.restarts = 6;
        Weights loaded = Weights.normalise(old);
        assertEquals(0, loaded.restarts);
        assertEquals(2, loaded.settingsVersion);
    }

    @Test
    void anOldFileWithAnotherRunCountKeepsIt() {
        Weights old = new Weights();
        old.settingsVersion = 0;
        old.restarts = 10;
        assertEquals(10, Weights.normalise(old).restarts);
    }

    @Test
    void aCurrentFileKeepsSixRunsIfSetOnPurpose() {
        Weights current = new Weights();
        current.settingsVersion = 2;
        current.restarts = 6;
        assertEquals(6, Weights.normalise(current).restarts);
    }

    @Test
    void automaticRunsAreOnePerThreadAndAtLeastSix() {
        Weights weights = new Weights();
        weights.restarts = 0;
        weights.threads = 22;
        assertEquals(22, weights.restartCount());
        weights.threads = 2;
        assertEquals(6, weights.restartCount());
    }
}
