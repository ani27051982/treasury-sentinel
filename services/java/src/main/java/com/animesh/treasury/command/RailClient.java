// Author: Animesh Kumar Dubey
package com.animesh.treasury.command;

import com.animesh.treasury.command.ActionBoundary.Permit;
import com.animesh.treasury.config.Guards;
import com.animesh.treasury.config.Guards.Guard;
import com.animesh.treasury.config.Guards.NotCalledException;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.intake.Masking;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.ObjectMapper;

/**
 * Talks to the payment rail. Every request is signed. A command goes out once; when its answer is
 * lost, the rail is asked what happened, and asked to ignore a command that it never received.
 */
@Component
public class RailClient {
    private final RestClient http;
    private final Guard sending;
    private final Guard asking;
    private final SecretKeySpec secret;
    private final ObjectMapper json;
    private final Clock clock;

    public RailClient(@Qualifier("railRestClient") RestClient http, Guards guards, TreasuryProperties settings,
            ObjectMapper json, Clock clock) {
        this.http = http;
        this.sending = guards.named("rail", settings.rail().command());
        // Asking has its own breaker: it is how a command with an unknown result gets settled.
        this.asking = guards.named("rail-status", settings.rail().command());
        this.secret = new SecretKeySpec(settings.rail().signingSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.json = json;
        this.clock = clock;
    }

    private record Command(String commandId, String tenant, String paymentKey, String action) {
    }

    /** @param status DONE, REFUSED or VOID */
    private record Answer(RailCommand.Status status, String reference, String detail) {
        RailResult result() {
            return status == null || !status.isFinal() ? RailResult.unknown("The rail gave no result")
                    : new RailResult(status, reference, detail);
        }
    }

    public RailResult send(String commandId, Permit permit) {
        String body = json.writeValueAsString(
                new Command(commandId, permit.tenant(), permit.paymentKey(), permit.action().name()));
        try {
            return sending.call(() -> post("/commands", body)).result();
        } catch (NotCalledException refused) {
            return RailResult.voided("Not sent: " + refused.getMessage());
        } catch (HttpClientErrorException error) {
            // 422 is about this payment. Anything else, such as a wrong signature, is about us and can be put right.
            return error.getStatusCode().value() == 422 ? RailResult.refused("The rail refused this command")
                    : RailResult.voided("The rail answered " + error.getStatusCode().value());
        } catch (RestClientException | NullPointerException lost) {
            return RailResult.unknown("No answer from the rail");
        }
    }

    public RailResult ask(String commandId) {
        try {
            String path = "/commands/" + commandId;
            return asking.call(() -> found(() -> http.get().uri(path)
                    .headers(headers -> sign(headers::set, path, "")).retrieve().body(Answer.class), path)).result();
        } catch (NotCalledException | RestClientException | NullPointerException lost) {
            return RailResult.unknown("The rail does not say what it did");
        }
    }

    /** "Never received" is not enough, because the command may still be on its way: the rail must promise to ignore it. */
    private Answer found(Supplier<Answer> question, String path) {
        try {
            return question.get();
        } catch (HttpClientErrorException.NotFound neverArrived) {
            return post(path + "/void", "{}");
        }
    }

    private Answer post(String path, String body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).headers(headers -> sign(headers::set, path, body))
                .body(body).retrieve().body(Answer.class);
    }

    /** The signature covers the path and the time as well, so a request cannot be used for something else. */
    private void sign(BiConsumer<String, String> header, String path, String body) {
        String at = Long.toString(clock.instant().getEpochSecond());
        header.accept("X-Signed-At", at);
        header.accept("X-Signature", Masking.hmac(secret, at + "." + path + "." + body));
    }
}
