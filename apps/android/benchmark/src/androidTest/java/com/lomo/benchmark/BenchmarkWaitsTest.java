package com.lomo.benchmark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class BenchmarkWaitsTest {
    @Test
    public void satisfiedWaitContinues() {
        BenchmarkWaits.requireSatisfied(Boolean.TRUE, "sheet stayed open");
    }

    @Test
    public void timedOutWaitFailsWithScenarioMessage() {
        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> BenchmarkWaits.requireSatisfied(Boolean.FALSE, "sheet stayed open"));
        assertEquals("sheet stayed open", error.getMessage());
    }

    @Test
    public void absentWaitFailsWithScenarioMessage() {
        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> BenchmarkWaits.requireSatisfied(null, "drawer stayed open"));
        assertEquals("drawer stayed open", error.getMessage());
    }
}
