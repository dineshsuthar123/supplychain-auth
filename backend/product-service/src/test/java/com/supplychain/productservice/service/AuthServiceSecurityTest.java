package com.supplychain.productservice.service;

import com.supplychain.productservice.dto.SiweLoginRequest;
import com.supplychain.productservice.entity.User;
import com.supplychain.productservice.repository.TenantRepository;
import com.supplychain.productservice.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AuthServiceSecurityTest {
    private final UserRepository users = mock(UserRepository.class);
    private final TenantRepository tenants = mock(TenantRepository.class);
    private final JwtService jwt = new JwtService(UUID.randomUUID().toString() + UUID.randomUUID(), 900_000, 1_209_600_000);
    private final AuthService auth = new AuthService(users, jwt, tenants);

    @Test
    void walletLoginCannotIssueTokensOrAllocateNonces() {
        assertThatThrownBy(() -> auth.generateNonce("0xvictim"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> auth.loginWithWallet(new SiweLoginRequest()))
                .isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(users, tenants);
    }

    @Test
    void legacyRefreshCredentialMigratesAndOldTokenIsRejected() {
        UUID id = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        String original = jwt.generateRefreshToken(id, tenant);
        User user = User.builder().id(id).tenantId(tenant).email("operator@example.test").role("AUDITOR")
                .enabled(true).refreshTokenHash(new BCryptPasswordEncoder().encode(original))
                .refreshTokenExpiresAt(Instant.now().plusSeconds(3600)).build();
        when(users.findForSessionUpdateById(id)).thenReturn(Optional.of(user));

        var rotated = auth.refreshToken(original);

        assertThat(user.getRefreshTokenHash()).startsWith(RefreshTokenDigest.PREFIX);
        assertThat(RefreshTokenDigest.matches(rotated.getRefreshToken(), user.getRefreshTokenHash())).isTrue();
        assertThat(RefreshTokenDigest.matches(original, user.getRefreshTokenHash())).isFalse();
        assertThatThrownBy(() -> auth.refreshToken(original)).hasMessageContaining("rotated or expired");
        verify(users, times(2)).findForSessionUpdateById(id);
    }

    @Test
    void refreshDigestComparesTheEntireTokenBeyondBcryptInputLimit() {
        String prefix = "a".repeat(100);
        String stored = RefreshTokenDigest.hash(prefix + "first-signature");
        assertThat(RefreshTokenDigest.matches(prefix + "first-signature", stored)).isTrue();
        assertThat(RefreshTokenDigest.matches(prefix + "other-signature", stored)).isFalse();
        assertThat(RefreshTokenDigest.matches(null, stored)).isFalse();
        assertThat(RefreshTokenDigest.matches(prefix, null)).isFalse();
    }
}
