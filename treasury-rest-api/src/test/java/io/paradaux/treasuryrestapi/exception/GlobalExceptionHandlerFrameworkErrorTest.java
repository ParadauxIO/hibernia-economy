package io.paradaux.treasuryrestapi.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.ErrorResponseException;

class GlobalExceptionHandlerFrameworkErrorTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/x");

    @Test
    void clientStatusKeepsItsStatusInTheEnvelope() {
        var response = handler.handleFrameworkClientError(new ErrorResponseException(HttpStatus.CONFLICT), request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().error()).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void serverStatusIsAnInternalError() {
        var response = handler.handleFrameworkClientError(
                new ErrorResponseException(HttpStatus.INTERNAL_SERVER_ERROR), request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().error()).isEqualTo("INTERNAL_ERROR");
    }
}
