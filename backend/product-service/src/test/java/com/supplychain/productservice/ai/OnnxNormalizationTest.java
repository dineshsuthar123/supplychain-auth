package com.supplychain.productservice.ai;

import com.supplychain.productservice.exception.ModelNotAvailableException;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.*;

class OnnxNormalizationTest {
    @Test
    void normalizesLargeFiniteComponentsWithoutFloatSquareOverflow() {
        float[] values = new float[128];
        Arrays.fill(values, Float.MAX_VALUE);
        float[] output = OnnxEmbeddingService.normalise(values);
        double squaredNorm = 0;
        for (float value : output) {
            assertThat(Float.isFinite(value)).isTrue();
            squaredNorm += (double) value * value;
        }
        assertThat(squaredNorm).isCloseTo(1, within(0.000001));
    }

    @Test
    void invalidModelOutputsNeverReachTheDatabase() {
        assertThatThrownBy(() -> OnnxEmbeddingService.normalise(new float[128])).isInstanceOf(ModelNotAvailableException.class);
        assertThatThrownBy(() -> OnnxEmbeddingService.normalise(new float[127])).isInstanceOf(ModelNotAvailableException.class);
        for (float invalid : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            float[] values = new float[128];
            values[0] = invalid;
            assertThatThrownBy(() -> OnnxEmbeddingService.normalise(values)).isInstanceOf(ModelNotAvailableException.class);
        }
    }
}
