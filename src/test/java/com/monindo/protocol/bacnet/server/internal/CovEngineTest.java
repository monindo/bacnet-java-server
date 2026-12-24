package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** When a REAL value counts as changed for a COV notification. */
class CovEngineTest {

    @Test
    void aRealChangesByTheIncrement() {
        assertThat(CovEngine.beyond(1f, 1.4f, 0.5f)).isFalse();
        assertThat(CovEngine.beyond(1f, 1.5f, 0.5f)).isTrue();
        assertThat(CovEngine.beyond(1f, 1.1f, 0f)).isTrue();
        assertThat(CovEngine.beyond(1f, 1f, 0f)).isFalse();
    }

    @Test
    void aValueThatStaysNanOrInfiniteIsNotNotifiedAgain() {
        for (float increment : new float[] {0f, 0.5f}) {
            assertThat(CovEngine.beyond(Float.NaN, Float.NaN, increment)).isFalse();
            assertThat(CovEngine.beyond(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, increment)).isFalse();
            assertThat(CovEngine.beyond(1f, Float.NaN, increment)).isTrue();
            assertThat(CovEngine.beyond(Float.NaN, 1f, increment)).isTrue();
            assertThat(CovEngine.beyond(1f, Float.NEGATIVE_INFINITY, increment)).isTrue();
        }
    }
}
