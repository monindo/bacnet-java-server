package com.monindo.protocol.bacnet.server.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.monindo.protocol.bacnet.server.simulator.SimulatorOptions.Generator;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The generators, driven step by step: no thread, no sleep. */
class ValueGeneratorTest {

    private static List<Double> run(Generator kind, long seed, double min, double max, double start, int steps) {
        List<Double> values = new ArrayList<>();
        ValueGenerator g = new ValueGenerator(kind, seed);
        g.add(min, max, start, values::add);
        for (int i = 0; i < steps; i++) {
            g.step();
        }
        return values;
    }

    @Test
    void theRampAddsOnePercentOfTheRangeThenGoesBackToTheMinimum() {
        List<Double> values = run(Generator.RAMP, 1, 0, 10, 9.85, 3);
        assertThat(values.get(0)).isCloseTo(9.95, within(1e-9));
        assertThat(values.get(1)).as("past the maximum").isEqualTo(0.0);
        assertThat(values.get(2)).isCloseTo(0.1, within(1e-9));
    }

    @Test
    void aStartOutOfTheRangeIsMovedIntoIt() {
        assertThat(run(Generator.RAMP, 1, 0, 10, 50, 1)).containsExactly(0.0);
        assertThat(run(Generator.RAMP, 1, 0, 10, -5, 1).get(0)).isCloseTo(0.1, within(1e-9));
        assertThat(run(Generator.RAMP, 1, 0, 10, Double.NaN, 1).get(0)).isCloseTo(0.1, within(1e-9));
    }

    @Test
    void aRangeOfOneValueKeepsThatValue() {
        assertThat(run(Generator.RAMP, 1, 5, 5, 5, 3)).containsExactly(5.0, 5.0, 5.0);
        assertThat(run(Generator.WALK, 1, 5, 5, 5, 3)).containsExactly(5.0, 5.0, 5.0);
    }

    @Test
    void theWalkStaysInTheRangeAndRepeatsWithTheSameSeed() {
        List<Double> a = run(Generator.WALK, 7, -20, 20, 19.9, 2000);
        assertThat(a).allSatisfy(v -> assertThat(v).isBetween(-20.0, 20.0));
        for (int i = 1; i < a.size(); i++) {
            assertThat(Math.abs(a.get(i) - a.get(i - 1))).as("step %d", i).isLessThanOrEqualTo(0.4 + 1e-9);
        }
        assertThat(run(Generator.WALK, 7, -20, 20, 19.9, 2000)).isEqualTo(a);
        assertThat(run(Generator.WALK, 8, -20, 20, 19.9, 2000)).isNotEqualTo(a);
    }

    @Test
    void aTargetThatRefusesAValueIsRemovedAndTheOthersGoOn() {
        ValueGenerator g = new ValueGenerator(Generator.RAMP, 1);
        List<Double> kept = new ArrayList<>();
        g.add(0, 100, 0, v -> {
            throw new IllegalStateException("closed");
        });
        g.add(0, 100, 0, v -> {
            throw new IllegalArgumentException("out of range");
        });
        g.add(0, 100, 0, kept::add);
        assertThat(g.size()).isEqualTo(3);
        g.step();
        g.step();
        assertThat(g.size()).isEqualTo(1);
        assertThat(kept).containsExactly(1.0, 2.0);
    }

    @Test
    void aRangeMustBeFiniteAndInOrder() {
        ValueGenerator g = new ValueGenerator(Generator.RAMP, 1);
        assertThatThrownBy(() -> g.add(1, 0, 0, v -> { })).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> g.add(Double.NEGATIVE_INFINITY, 0, 0, v -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> g.add(0, Double.NaN, 0, v -> { })).isInstanceOf(IllegalArgumentException.class);
        assertThat(g.size()).isZero();
    }
}
