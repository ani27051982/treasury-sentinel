// Author: Animesh Kumar Dubey
package com.animesh.treasury.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Every setting of this service. The values are in application.yml, with a reason where one is needed. */
@ConfigurationProperties("treasury")
public record TreasuryProperties(Intake intake, Screening screening, Intelligence intelligence, Rail rail,
        Cases cases, Outbox outbox, Audit audit) {

    /** @param accountSecret turns beneficiary accounts into keys, so no account number leaves this service */
    public record Intake(boolean feedsEnabled, Duration mayBeAhead, String accountSecret, Duration alertOnce) {
    }

    public record Screening(int batch, Duration claimFor) {
    }

    /** @param clientRegistration the sign-in used for calls to the risk service; empty calls without a token */
    public record Intelligence(URI baseUrl, String clientRegistration, Call score, Call forecast, Call model) {
    }

    /** How one kind of outside call is protected. */
    public record Call(Duration timeout, int atOnce, int window, int minimumCalls, Duration openFor) {
    }

    public record Rail(URI baseUrl, String signingSecret, Call command, List<Duration> statusChecks,
            Duration laterChecks, Duration retryAfter) {
    }

    public record Cases(Duration staleAfter) {
    }

    /** @param claimFor longer than any single send can take, or two replicas could send one event */
    public record Outbox(int batch, Duration claimFor, Duration keepSentFor) {
    }

    /** @param endpoint object storage other than Amazon S3; empty uses S3 itself */
    public record Audit(boolean archiveEnabled, Storage storage, String bucket, String endpoint, String region,
            boolean pathStyle, Duration keepFor) {
        public enum Storage { S3, GCS, AZURE }
    }
}
