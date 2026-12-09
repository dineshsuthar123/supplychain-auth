package com.supplychain.productservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.ArrayList;
import java.util.Collections;
import static org.assertj.core.api.Assertions.*;

class EmbeddingValidatorTest {
    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MAX_VALUE})
    void rejectsNonFiniteOrFloatOverflow(double value) {
        var values = new ArrayList<>(Collections.nCopies(128, 0.125));
        values.set(12, value);
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.toFloatArray(values));
    }

    @Test
    void rejectsNullZeroUnderflowAndWrongDimension() {
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.toFloatArray(null));
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.toFloatArray(Collections.nCopies(127, 1d)));
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.toFloatArray(Collections.nCopies(128, 0d)));
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.toFloatArray(Collections.nCopies(128, Double.MIN_VALUE)));
        var values = new ArrayList<>(Collections.nCopies(128, 0.125));
        values.set(10, null);
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.toFloatArray(values));
    }

    @Test
    void preservesRepresentableComponentsAndValidatesIdentifiers() {
        assertThat(EmbeddingValidator.toFloatArray(Collections.nCopies(128, 0.125))).containsOnly(0.125f);
        EmbeddingValidator.validateProductId("tenant/product");
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.validateProductId(" "));
        assertThatIllegalArgumentException().isThrownBy(() -> EmbeddingValidator.validateProductId("x".repeat(256)));
    }
}
