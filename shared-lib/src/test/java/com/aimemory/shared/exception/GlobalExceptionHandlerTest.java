package com.aimemory.shared.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void responseStatusException_preserves_status_and_reason() {
        ResponseStatusException ex = new ResponseStatusException(
                HttpStatus.FORBIDDEN, "ROLE_ADMIN is required");

        ResponseEntity<ErrorResponse> response = handler.handleResponseStatusException(ex);

        assertEquals(403, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertEquals(403, response.getBody().status());
        assertEquals("FORBIDDEN", response.getBody().errorCode());
        assertEquals("ROLE_ADMIN is required", response.getBody().message());
    }

    @Test
    void responseStatusException_uses_status_text_when_reason_missing() {
        ResponseStatusException ex = new ResponseStatusException(HttpStatus.NOT_FOUND);

        ResponseEntity<ErrorResponse> response = handler.handleResponseStatusException(ex);

        assertEquals(404, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertEquals("NOT_FOUND", response.getBody().errorCode());
        assertEquals("404 NOT_FOUND", response.getBody().message());
    }
}
