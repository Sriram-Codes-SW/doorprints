/*
 * Copyright 2026 Sriram (Sriram-Codes-SW)
 *
 * This file is part of Doorprints.
 *
 * Doorprints is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, version 3 of the License.
 *
 * Doorprints is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with Doorprints (the file LICENSE;
 * the file NOTICE has additional permissions under section 7). If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package app.doorprints.server.common;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

/** RFC 7807 errors. Messages are short and never include stack traces or request bodies (SEC-015). */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(NotFoundException.class)
    public ProblemDetail notFound(NotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(ConflictException.class)
    public ProblemDetail conflict(ConflictException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    /**
     * Validation failure of a request body: 400 listing each field and its message. Sorted: the violations come from a
     * set, so their order differs between requests, and an answer that changes with no change in the request reads as a
     * SQL injection to the ZAP API scan (rule 40018 on PUT /api/records, 2026-12-21).
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail invalid(MethodArgumentNotValidException e) {
        var detail = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
    }

    /**
     * Validation failure of a path or query parameter, or (once a method has such a constraint) of its body: 400 naming
     * the parameter and its messages, in a fixed order (see {@link #invalid}; Spring Boot 4.2 made the body's two
     * {@code @Pattern} messages of a record arrive in either order).
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ProblemDetail invalidParams(HandlerMethodValidationException e) {
        var detail = e.getParameterValidationResults().stream()
                .map(r -> r.getMethodParameter().getParameterName() + ": " + r.getResolvableErrors().stream()
                        .map(err -> String.valueOf(err.getDefaultMessage())).sorted().collect(Collectors.joining(", ")))
                .collect(Collectors.joining("; "));
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail.isBlank() ? "Invalid request" : detail);
    }

    /**
     * A body that is not JSON, or has a value of the wrong type. Without this the answer is Spring's default error
     * page, whose {@code timestamp} changes with every request: the ZAP API scan read the difference between its
     * "AND 1=1" and "AND 1=2" answers as a SQL injection on {@code POST /api/import} and failed the gate (S4b-BL-89,
     * PR 78). The answer is fixed and says nothing of the body.
     */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ProblemDetail unreadable(Exception e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Malformed request");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ProblemDetail tooLarge(MaxUploadSizeExceededException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, "Upload too large (max 5 MB per photo)");
    }

    /**
     * A body that says it is multipart but cannot be read as one (no boundary, a broken part): the client's error,
     * not a 500 with a stack trace in the log. Found by the release security gate's ZAP API scan (TC-S-04, 2026-09-29).
     * A too-large upload is its own subclass and keeps its 413 above.
     */
    @ExceptionHandler(MultipartException.class)
    public ProblemDetail malformedUpload(MultipartException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Malformed multipart upload");
    }

    /**
     * A refusal the server wrote for its caller: 400 with that message. It is the only
     * {@link IllegalArgumentException} whose text is meant to be read by a client.
     */
    @ExceptionHandler(BadRequestException.class)
    public ProblemDetail badRequest(BadRequestException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /**
     * Any other {@code IllegalArgumentException} came from a library or from code that did not mean to speak to the
     * client, and its text can name internals (a class, a column, a value): 400 with a fixed text (SEC-015).
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail illegalArgument(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Malformed request");
    }
}
