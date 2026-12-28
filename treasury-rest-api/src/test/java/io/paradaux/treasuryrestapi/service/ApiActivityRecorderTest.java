package io.paradaux.treasuryrestapi.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.paradaux.treasuryrestapi.mapper.ApiActivityMapper;
import io.paradaux.treasuryrestapi.security.ClientAddress;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class ApiActivityRecorderTest {

    private final ApiActivityMapper mapper = mock(ApiActivityMapper.class);
    private final FeatureFlagService flags = mock(FeatureFlagService.class);
    private final ApiActivityRecorder recorder = new ApiActivityRecorder(mapper, flags, 2);
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/x");

    @BeforeEach
    void authenticate() {
        when(flags.isEnabled(ApiActivityRecorder.FLAG)).thenReturn(true);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var token = new VerifiedToken(7, UUID.randomUUID(), "PERSONAL", 1L, null);
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(token, null, List.of()));
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    private void from(String address) {
        request.removeHeader(ClientAddress.GATEWAY_HEADER);
        request.addHeader(ClientAddress.GATEWAY_HEADER, address);
        recorder.countAddress();
    }

    @Test
    void countsAreAggregatedAndTheBufferIsBounded() {
        from("203.0.113.1");
        from("203.0.113.1");
        from("203.0.113.2");
        from("203.0.113.3");
        recorder.flushAddressCounts();

        verify(mapper).addAddressUsage(eq("KEY"), eq(7L), eq("203.0.113.1"), any(), any(), eq(2L));
        verify(mapper).addAddressUsage(eq("KEY"), eq(7L), eq("203.0.113.2"), any(), any(), eq(1L));
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void aFailedFlushKeepsTheCountsForLater() {
        from("203.0.113.1");
        doThrow(new IllegalStateException("down"))
                .doNothing()
                .when(mapper)
                .addAddressUsage(any(), anyLong(), any(), any(), any(), anyLong());
        recorder.flushAddressCounts();
        from("203.0.113.1");
        recorder.flushAddressCounts();

        verify(mapper).addAddressUsage(eq("KEY"), eq(7L), eq("203.0.113.1"), any(), any(), eq(2L));
    }

    @Test
    void nothingIsWrittenWhileTheFlagIsOff() {
        from("203.0.113.1");
        when(flags.isEnabled(ApiActivityRecorder.FLAG)).thenReturn(false);
        recorder.countAddress();
        recorder.recordPayment(1);
        recorder.recordChange(204);
        recorder.flushAddressCounts();
        verifyNoInteractions(mapper);
    }

    @Test
    void aFailedChangeRecordIsSwallowed() {
        doThrow(new IllegalStateException("down"))
                .when(mapper)
                .insertActivity(any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any());
        recorder.recordChange(204);
    }

    @Test
    void aRateLimitedRequestIsCountedButWritesNoRow() {
        recorder.recordChange(429);
        verifyNoInteractions(mapper);

        recorder.recordChange(403);
        verify(mapper).insertActivity(eq(7L), any(), any(), any(), any(), any(), any(), eq(403), any(), any(), any());
    }
}
