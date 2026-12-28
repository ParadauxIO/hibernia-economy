package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.paradaux.treasuryrestapi.dto.TransactionFeedResponse;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import org.junit.jupiter.api.Test;

class AppApiServiceTest {

    @Test
    void aFailureToRecordUseDoesNotFailTheRead() {
        AppAccessService access = mock(AppAccessService.class);
        AppGrantMapper grants = mock(AppGrantMapper.class);
        TransactionService transactions = mock(TransactionService.class);
        TransactionFeedResponse feed = mock(TransactionFeedResponse.class);
        AppGrant grant = new AppGrant();
        grant.setGrantId(1);
        grant.setAccountId(2);
        when(access.workingApp(any())).thenReturn(new DeveloperApp());
        when(access.activeGrant(any(), any(), any())).thenReturn(grant);
        when(transactions.readFeed(2, 0, 10)).thenReturn(feed);
        doThrow(new IllegalStateException("locked")).when(grants).touch(1);
        var service = new AppApiService(
                access,
                mock(DeveloperAppGate.class),
                mock(DeveloperAppMapper.class),
                grants,
                mock(AppRules.class),
                mock(AccountMapper.class),
                transactions);

        assertThat(service.transactions(null, 0, 10)).isSameAs(feed);
    }
}
