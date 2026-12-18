// Author: Animesh Kumar Dubey
package com.portfolio.knowledge;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
class SecurityConfigTest {
    @Autowired
    private JwtAuthenticationConverter converter;

    @Test
    void mapsOnlyStringRealmRolesToAuthorities() {
        Jwt jwt = token(Map.of("roles", List.of("viewer", 42, "approver")));

        var authorities = converter.convert(jwt).getAuthorities();

        assertEquals(2, authorities.size());
        assertEquals(List.of("ROLE_approver", "ROLE_viewer"),
            authorities.stream().map(Object::toString).sorted().toList());
    }

    @Test
    void returnsNoAuthoritiesWhenRealmClaimIsMissing() {
        Jwt jwt = Jwt.withTokenValue("test-token")
            .header("alg", "none")
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(60))
            .build();
        assertEquals(0, converter.convert(jwt).getAuthorities().size());
    }

    @Test
    void returnsNoAuthoritiesWhenRolesClaimHasWrongShape() {
        assertEquals(0, converter.convert(token(Map.of("roles", "viewer"))).getAuthorities().size());
    }

    private Jwt token(Map<String, Object> realmAccess) {
        return Jwt.withTokenValue("test-token")
            .header("alg", "none")
            .claim("realm_access", realmAccess)
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(60))
            .build();
    }
}
