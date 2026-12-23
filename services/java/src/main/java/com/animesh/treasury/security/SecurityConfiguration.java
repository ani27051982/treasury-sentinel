// Author: Animesh Kumar Dubey
package com.animesh.treasury.security;

import jakarta.servlet.DispatcherType;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Who may do what. The gateway checks the token first; this service checks it again and decides. A
 * token without a tenant is refused, because nothing here belongs to nobody.
 */
@Configuration
public class SecurityConfiguration {
    public static final String TENANT = "tenant";
    public static final String VIEWER = "VIEWER";
    public static final String RISK_OFFICER = "RISK_OFFICER";
    public static final String APPROVER = "APPROVER";
    public static final String SENIOR_APPROVER = "SENIOR_APPROVER";
    public static final String MODEL_APPROVER = "MODEL_APPROVER";
    public static final String AUDITOR = "AUDITOR";
    public static final String PAYMENT_SOURCE = "PAYMENT_SOURCE";

    @Bean
    SecurityFilterChain security(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(paths -> paths
                        // An error page is not a sign-in problem: without this, a 500 reads as a 401.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**", "/actuator/health", "/actuator/info",
                                "/actuator/prometheus").permitAll()
                        .requestMatchers("/api/v1/payment-events/**", "/api/v1/balance-events")
                                .hasRole(PAYMENT_SOURCE)
                        .requestMatchers(HttpMethod.POST, "/api/v1/cases/*/proposals", "/api/v1/cases/*/investigations",
                                "/api/v1/models/*/training-runs").hasRole(RISK_OFFICER)
                        .requestMatchers(HttpMethod.POST, "/api/v1/cases/*/confirmations")
                                .hasAnyRole(APPROVER, SENIOR_APPROVER)
                        .requestMatchers(HttpMethod.POST, "/api/v1/models/*/versions/*/decisions")
                                .hasRole(MODEL_APPROVER)
                        .requestMatchers("/api/v1/audit/**", "/api/v1/reports/**").hasRole(AUDITOR)
                        .requestMatchers(HttpMethod.POST, "/api/v1/scenarios").hasRole(VIEWER)
                        .requestMatchers(HttpMethod.GET, "/api/v1/**").hasRole(VIEWER)
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(SecurityConfiguration::authenticated)))
                .build();
    }

    static JwtAuthenticationToken authenticated(Jwt jwt) {
        String tenant = jwt.getClaimAsString(TENANT);
        if (tenant == null || tenant.isBlank()) {
            throw new BadCredentialsException("The token names no tenant");
        }
        Object access = jwt.getClaims().get("realm_access");
        List<?> roles = access instanceof Map<?, ?> map && map.get("roles") instanceof List<?> list ? list : List.of();
        String name = jwt.getClaimAsString("preferred_username");
        return new JwtAuthenticationToken(jwt, roles.stream()
                .map(role -> new SimpleGrantedAuthority("ROLE_" + String.valueOf(role).toUpperCase().replace('-', '_')))
                .toList(), name == null ? jwt.getSubject() : name);
    }
}
