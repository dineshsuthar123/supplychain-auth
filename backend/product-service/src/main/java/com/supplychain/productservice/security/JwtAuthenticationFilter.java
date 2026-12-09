package com.supplychain.productservice.security;

import com.supplychain.productservice.service.JwtService;
import com.supplychain.productservice.tenant.TenantContext;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private static final Set<String> ROLES = Set.of("USER", "MANUFACTURER", "VERIFIER", "AUDITOR", "ADMIN");
    private final JwtService jwtService;
    public JwtAuthenticationFilter(JwtService jwtService) { this.jwtService = jwtService; }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        try {
            String header = request.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                try {
                    // Verify the signature and parse claims once per request.
                    var claims = jwtService.parseToken(header.substring(7));
                    String role = claims.get("role", String.class);
                    String tenant = claims.get("tenant_id", String.class);
                    if ("access".equals(claims.get("type", String.class)) && role != null && ROLES.contains(role)
                            && tenant != null && claims.getSubject() != null) {
                        UUID tenantId = UUID.fromString(tenant);
                        UUID userId = UUID.fromString(claims.getSubject());
                        var auth = new UsernamePasswordAuthenticationToken(userId, null,
                                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
                        TenantContext.set(tenantId);
                        SecurityContextHolder.getContext().setAuthentication(auth);
                    }
                } catch (JwtException | IllegalArgumentException invalidToken) {
                    // The authorization policy returns 401 for malformed credentials.
                    TenantContext.clear();
                    SecurityContextHolder.clearContext();
                }
            }
            chain.doFilter(request, response);
        } finally { TenantContext.clear(); SecurityContextHolder.clearContext(); }
    }
}
