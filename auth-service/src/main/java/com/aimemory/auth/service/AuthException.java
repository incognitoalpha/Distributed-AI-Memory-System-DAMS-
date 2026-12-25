package com.aimemory.auth.service;

import org.springframework.http.HttpStatus;

/**
 * Typed authentication/authorization failure carrying an HTTP status and stable error code.
 */
public class AuthException extends RuntimeException {

    private final HttpStatus status;
    private final String errorCode;

    public AuthException(HttpStatus status, String errorCode, String message) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public static AuthException badRequest(String message) {
        return new AuthException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }

    public static AuthException unauthorized(String errorCode, String message) {
        return new AuthException(HttpStatus.UNAUTHORIZED, errorCode, message);
    }

    public static AuthException forbidden(String message) {
        return new AuthException(HttpStatus.FORBIDDEN, "FORBIDDEN", message);
    }

    public static AuthException notFound(String message) {
        return new AuthException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
    }

    public static AuthException conflict(String errorCode, String message) {
        return new AuthException(HttpStatus.CONFLICT, errorCode, message);
    }
}
