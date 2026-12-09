package com.supplychain.productservice.service;

import java.util.Arrays;
import java.util.List;

/** Validation at the service boundary, including values narrowed to pgvector's float32 format. */
public final class EmbeddingValidator {
    public static final int DIMENSIONS = 128;

    private EmbeddingValidator() { }

    public static void validateProductId(String productId) {
        if (productId == null || productId.isBlank()
                || productId.codePointCount(0, productId.length()) > 255) {
            throw new IllegalArgumentException("Product ID must contain 1 to 255 characters");
        }
    }

    public static float[] toFloatArray(List<Double> embedding) {
        if (embedding == null || embedding.size() != DIMENSIONS) {
            throw new IllegalArgumentException("Embedding must contain exactly 128 dimensions");
        }
        float[] values = new float[DIMENSIONS];
        double squaredNorm = 0;
        for (int i = 0; i < values.length; i++) {
            Double value = embedding.get(i);
            if (value == null || !Double.isFinite(value) || !Float.isFinite(value.floatValue())) {
                throw new IllegalArgumentException("Embedding values must be finite float32 numbers");
            }
            values[i] = value.floatValue();
            squaredNorm += (double) values[i] * values[i];
        }
        if (squaredNorm == 0) {
            throw new IllegalArgumentException("Embedding must have a nonzero norm after float32 conversion");
        }
        return values;
    }

    public static String toPgVectorLiteral(float[] values) {
        return Arrays.toString(values);
    }
}
