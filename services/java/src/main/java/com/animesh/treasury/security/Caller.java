// Author: Animesh Kumar Dubey
package com.animesh.treasury.security;

import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Who is calling, and for which company. Every query is limited to the caller's tenant. */
public record Caller(String tenant, String id, String name, Set<String> roles) {
    public static Caller of(JwtAuthenticationToken token) {
        return new Caller(token.getToken().getClaimAsString(SecurityConfiguration.TENANT), token.getToken().getSubject(),
                token.getName(), token.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                        .collect(Collectors.toUnmodifiableSet()));
    }

    public boolean has(String role) {
        return roles.contains("ROLE_" + role);
    }
}
