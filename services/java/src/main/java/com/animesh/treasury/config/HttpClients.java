// Author: Animesh Kumar Dubey
package com.animesh.treasury.config;

import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.web.client.RestClient;

/** One client per kind of call, each with its own time limits: a client without them can wait for ever. */
@Configuration
public class HttpClients {
    @Bean
    RestClient scoringRestClient(RestClient.Builder builder, TreasuryProperties settings,
            ObjectProvider<ClientRegistrationRepository> registrations) {
        return riskService(builder, settings, registrations, settings.intelligence().score().timeout());
    }

    @Bean
    RestClient forecastRestClient(RestClient.Builder builder, TreasuryProperties settings,
            ObjectProvider<ClientRegistrationRepository> registrations) {
        return riskService(builder, settings, registrations, settings.intelligence().forecast().timeout());
    }

    @Bean
    RestClient modelRestClient(RestClient.Builder builder, TreasuryProperties settings,
            ObjectProvider<ClientRegistrationRepository> registrations) {
        return riskService(builder, settings, registrations, settings.intelligence().model().timeout());
    }

    @Bean
    RestClient railRestClient(RestClient.Builder builder, TreasuryProperties settings) {
        return builder.baseUrl(settings.rail().baseUrl())
                .requestFactory(limited(settings.rail().command().timeout())).build();
    }

    private static RestClient riskService(RestClient.Builder builder, TreasuryProperties settings,
            ObjectProvider<ClientRegistrationRepository> registrations, Duration timeout) {
        TreasuryProperties.Intelligence service = settings.intelligence();
        builder.baseUrl(service.baseUrl()).requestFactory(limited(timeout));
        if (!service.clientRegistration().isBlank()) {
            builder.requestInterceptor(
                    new ServiceIdentity(registrations.getObject(), service.clientRegistration(), timeout));
        }
        return builder.build();
    }

    static SimpleClientHttpRequestFactory limited(Duration timeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        return factory;
    }
}
