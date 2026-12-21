package com.monindo.protocol.bacnet.server.simulator;

import com.monindo.protocol.bacnet.server.simulator.SimulatorOptions.Generator;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.function.DoubleConsumer;

/**
 * Makes the next value of each analog input at each step: a ramp, or a bounded random walk. The values are test data,
 * not secrets: the walk uses {@link SplittableRandom} with a seed, so two runs with the same seed give the same values.
 *
 * <p>Not thread-safe: add every target, then call {@link #step()} from one thread.
 */
final class ValueGenerator {

    /** One step is this part of the range. */
    static final double STEP = 0.01;

    private final Generator kind;
    private final SplittableRandom random;
    private final List<Target> targets = new ArrayList<>();

    /**
     * Makes a generator without targets.
     *
     * @param kind how the values change
     * @param seed the start of the random sequence of {@link Generator#WALK}
     */
    ValueGenerator(Generator kind, long seed) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.random = new SplittableRandom(seed);
    }

    /**
     * Adds a value to change at each step. The first value is {@code start}, moved into the range.
     *
     * @param min   the smallest value
     * @param max   the largest value, not smaller than {@code min}
     * @param start the value now
     * @param sink  receives each new value; when it throws {@link IllegalArgumentException} or
     *              {@link IllegalStateException}, the target is removed
     * @throws IllegalArgumentException if a bound is not finite or {@code min > max}
     */
    void add(double min, double max, double start, DoubleConsumer sink) {
        if (!Double.isFinite(min) || !Double.isFinite(max) || min > max) {
            throw new IllegalArgumentException("the range must be finite, with min <= max");
        }
        double first = Double.isFinite(start) ? Math.clamp(start, min, max) : min;
        targets.add(new Target(min, max, first, Objects.requireNonNull(sink, "sink")));
    }

    /**
     * The number of values that change.
     *
     * @return the targets that are still active
     */
    int size() {
        return targets.size();
    }

    /** Makes the next value of each target, in the order of {@link #add}, and gives it to its sink. */
    void step() {
        Iterator<Target> it = targets.iterator();
        while (it.hasNext()) {
            Target t = it.next();
            double range = t.max - t.min;
            double next = switch (kind) {
                case RAMP -> t.value + STEP * range > t.max ? t.min : t.value + STEP * range;
                case WALK -> Math.clamp(t.value + random.nextDouble(-1.0, 1.0) * STEP * range, t.min, t.max);
            };
            try {
                t.sink.accept(next);
                t.value = next;
            } catch (IllegalArgumentException | IllegalStateException e) {
                it.remove();
            }
        }
    }

    /** One changing value. */
    private static final class Target {
        private final double min;
        private final double max;
        private final DoubleConsumer sink;
        private double value;

        private Target(double min, double max, double value, DoubleConsumer sink) {
            this.min = min;
            this.max = max;
            this.value = value;
            this.sink = sink;
        }
    }
}
