// Author: Animesh Kumar Dubey
package com.animesh.treasury.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jwt.Jwt;

class SecurityConfigurationTest {
    private static Jwt token(Map<String, Object> claims) {
        return Jwt.withTokenValue("t").header("alg", "none").subject("id-1").claims(all -> all.putAll(claims)).build();
    }

    @Test
    void aTokenBecomesACaller() {
        var signedIn = SecurityConfiguration.authenticated(token(Map.of("tenant", "aurora", "preferred_username", "ravi",
                "realm_access", Map.of("roles", List.of("risk-officer", "viewer")))));
        Caller caller = Caller.of(signedIn);
        assertThat(caller).isEqualTo(new Caller("aurora", "id-1", "ravi", caller.roles()));
        assertThat(caller.has(SecurityConfiguration.RISK_OFFICER)).isTrue();
        assertThat(caller.has(SecurityConfiguration.APPROVER)).isFalse();
    }

    @Test
    void withoutATenantNobodyGetsIn() {
        for (Map<String, Object> claims : List.<Map<String, Object>>of(Map.of("a", 1), Map.of("tenant", " "))) {
            assertThatThrownBy(() -> SecurityConfiguration.authenticated(token(claims)))
                    .isInstanceOf(BadCredentialsException.class);
        }
    }

    @Test
    void aTokenWithoutRolesGetsNone() {
        for (Object access : List.of("text", Map.of("roles", "text"))) {
            var signedIn = SecurityConfiguration.authenticated(token(Map.of("tenant", "a", "realm_access", access)));
            assertThat(signedIn.getAuthorities()).isEmpty();
            assertThat(signedIn.getName()).isEqualTo("id-1");
        }
    }
}
