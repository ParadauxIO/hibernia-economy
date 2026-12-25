package io.paradaux.treasury.mappers;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import org.junit.jupiter.api.Test;

/** Routing lookups skip archived GOVERNMENT accounts; the uniqueness lookup does not (ADT-300). */
class ActiveGovernmentAccountLookupIT extends IntegrationTestBase {

    @Test
    void activeLookup_skipsAnArchivedAccount_whileTheNameLookupStillFindsIt() {
        AccountService accounts = injector.getInstance(AccountService.class);
        AccountMapper mapper = injector.getInstance(AccountMapper.class);
        Account government = accounts.createAccount(
                AccountType.GOVERNMENT, TreasuryConstants.VIRTUAL_TREASURY_OWNER, "DCGovernment");
        assertThat(mapper.findActiveGovernmentAccountByName("DCGovernment").getAccountId())
                .isEqualTo(government.getAccountId());

        accounts.archiveAccount(government.getAccountId());

        assertThat(mapper.findActiveGovernmentAccountByName("DCGovernment")).isNull();
        assertThat(mapper.findGovernmentAccountByName("DCGovernment")).isNotNull();
    }
}
