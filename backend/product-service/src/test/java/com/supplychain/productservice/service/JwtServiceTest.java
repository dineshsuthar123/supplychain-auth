package com.supplychain.productservice.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class JwtServiceTest {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"short", "changeme-at-least-256-bit-secret-key-here-yes",
            "supplychain-auth-secret-key-that-is-at-least-256-bits-long-for-hs256",
            "localTestSecretKeyForDevelopmentOnly123456789",
            "godModeSecretKeyForMaximumPerformance123456789"})
    void rejectsAbsentWeakAndPublishedSecrets(String secret) {
        assertThatIllegalArgumentException().isThrownBy(() -> new JwtService(secret, 900_000, 1_209_600_000))
                .withMessageContaining("JWT_SECRET");
    }

    @Test
    void validatesSignedIdentityAndRejectsOtherKeysOrMalformedInput() {
        JwtService jwt = service();
        UUID user = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        String token = jwt.generateAccessToken(user, tenant, "operator@example.test", "AUDITOR");
        assertThat(jwt.validateToken(token)).isTrue();
        assertThat(jwt.getTenantIdFromToken(token)).isEqualTo(tenant);
        assertThat(jwt.getUserIdFromToken(token)).isEqualTo(user);
        assertThat(service().validateToken(token)).isFalse();
        assertThat(jwt.validateToken("")).isFalse();
        assertThat(jwt.validateToken(null)).isFalse();
        assertThat(jwt.validateToken("broken.token.value")).isFalse();
    }

    @Test
    void refreshCredentialsAreUniqueEvenWhenIssuedTogether() {
        JwtService jwt = service();
        UUID user = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        String first = jwt.generateRefreshToken(user, tenant);
        String second = jwt.generateRefreshToken(user, tenant);
        assertThat(first).isNotEqualTo(second);
        assertThat(jwt.parseToken(first).getId()).isNotEqualTo(jwt.parseToken(second).getId());
    }

    private static JwtService service() {
        return new JwtService(UUID.randomUUID().toString() + UUID.randomUUID(), 900_000, 1_209_600_000);
    }
}
