package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.FirmMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class BusinessScopeTest {

    private static final long FIRM = 5L;

    private final FirmMapper firmMapper = mock(FirmMapper.class);

    private static VerifiedToken business(Long accountId) {
        return new VerifiedToken(1L, UUID.randomUUID(), KeyType.BUSINESS, accountId, FIRM);
    }

    private void assertForbidden(VerifiedToken token, long accountId) {
        ApiException e = catchThrowableOfType(
                () -> BusinessScope.requireAccount(firmMapper, token, accountId), ApiException.class);
        assertThat(e).isNotNull();
        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(e.getMessage()).isEqualTo("Account does not belong to the firm associated with this API key.");
    }

    @Test
    void firmWideKey_allowsAnyAccountOfTheFirm() {
        when(firmMapper.isFirmAccount(FIRM, 10L)).thenReturn(1);
        assertThatCode(() -> BusinessScope.requireAccount(firmMapper, business(null), 10L))
                .doesNotThrowAnyException();
    }

    @Test
    void firmWideKey_rejectsAnAccountOutsideTheFirm() {
        when(firmMapper.isFirmAccount(FIRM, 10L)).thenReturn(0);
        assertForbidden(business(null), 10L);
    }

    @Test
    void accountPinnedKey_allowsOnlyItsOwnAccount() {
        when(firmMapper.isFirmAccount(FIRM, 10L)).thenReturn(1);
        when(firmMapper.isFirmAccount(FIRM, 11L)).thenReturn(1);
        assertThatCode(() -> BusinessScope.requireAccount(firmMapper, business(10L), 10L))
                .doesNotThrowAnyException();
        assertForbidden(business(10L), 11L);
    }

    @Test
    void accountPinnedKey_rejectsItsAccountWhenNoLongerInTheFirm() {
        when(firmMapper.isFirmAccount(FIRM, 10L)).thenReturn(0);
        assertForbidden(business(10L), 10L);
    }
}
