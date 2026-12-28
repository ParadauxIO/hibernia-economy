package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

/** The auth filter answers 503 in the standard envelope when the key lookup cannot reach the database. */
class JwtAuthFilterDatabaseDownTest {

    @Test
    void keyLookupFailure_isServiceUnavailableEnvelope() throws Exception {
        JwtTokenVerifier verifier = mock(JwtTokenVerifier.class);
        when(verifier.verify(any())).thenThrow(new DataAccessResourceFailureException("connection refused"));
        JwtAuthFilter filter = new JwtAuthFilter(verifier, mock(AppCredentialVerifier.class), new ObjectMapper());

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        request.addHeader("Authorization", "Bearer abc.def.ghi");
        MockHttpServletResponse response = new MockHttpServletResponse();
        jakarta.servlet.FilterChain chain = mock(jakarta.servlet.FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("\"error\":\"SERVICE_UNAVAILABLE\"");
        verifyNoInteractions(chain);
    }
}
