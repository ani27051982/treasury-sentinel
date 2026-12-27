// Author: Animesh Kumar Dubey
package com.animesh.treasury.config;

import com.animesh.treasury.config.Guards.NotCalledException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Problem-detail answers. The base class handles malformed requests. */
@RestControllerAdvice
public class ApiErrors extends ResponseEntityExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler
    ProblemDetail problem(Problem error) {
        return ProblemDetail.forStatusAndDetail(error.getStatus(), error.getMessage());
    }

    /** The risk service refused the question, for example a model version that does not exist. */
    @ExceptionHandler
    ProblemDetail refused(HttpClientErrorException error) {
        LOG.warn("The risk service refused a request: {}", error.getStatusCode());
        String detail = null;
        ProblemDetail body = error.getResponseBodyAs(ProblemDetail.class);
        if (body != null) {
            detail = body.getDetail();
        }
        // A 401 or 403 there is about this service, never about the person.
        boolean ours = error.getStatusCode().value() == 401 || error.getStatusCode().value() == 403;
        return ProblemDetail.forStatusAndDetail(ours ? HttpStatus.BAD_GATEWAY : error.getStatusCode(),
                detail == null ? "The risk service refused this request" : detail);
    }

    @ExceptionHandler({NotCalledException.class, RestClientException.class})
    ResponseEntity<ProblemDetail> riskServiceAway(Exception error) {
        LOG.warn("The risk service did not answer: {}", error.getMessage());
        return later("The risk service is not answering. Try again in a moment.");
    }

    /** The database works and cannot hold this, such as an amount with too many digits. Trying again changes nothing. */
    @ExceptionHandler
    ProblemDetail notStorable(DataIntegrityViolationException error) {
        LOG.warn("The database refused a value: {}", error.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                "This holds a value that cannot be stored");
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ProblemDetail> databaseAway(Exception error) {
        LOG.error("The database did not do what was asked", error);
        return later("The service cannot reach its database. Nothing was changed. Try again in a moment.");
    }

    private static ResponseEntity<ProblemDetail> later(String detail) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "10")
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, detail));
    }
}
