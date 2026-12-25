package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.mappers.LedgerMapper;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.TransactionEntry;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Ordering, paging and the offset bound of the merged multi-account history read. */
class LedgerHistoryPagingIT extends IntegrationTestBase {

    private LedgerService ledgerService;
    private AccountService accountService;
    private LedgerMapper ledgerMapper;

    @BeforeEach
    void setUp() {
        ledgerService = injector.getInstance(LedgerService.class);
        accountService = injector.getInstance(AccountService.class);
        ledgerMapper = injector.getInstance(LedgerMapper.class);
        ledgerService.bootstrapGovernmentAccounts();
    }

    /** Seeds three accounts with uneven, interleaved activity and returns their ids. */
    private List<Integer> seedThreeAccounts() {
        UUID admin = UUID.randomUUID();
        List<UUID> players = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        List<Integer> ids = new ArrayList<>();
        for (UUID p : players) {
            ledgerService.resolveOrCreatePersonal(p);
            ids.add(accountService.getPersonalAccountId(p));
        }
        int[] rounds = {9, 3, 6};
        for (int round = 0; round < 9; round++) {
            for (int i = 0; i < 3; i++) {
                if (round < rounds[i]) {
                    ledgerService.adminGive(players.get(i), new BigDecimal("1.00"), "r" + round + "a" + i, admin);
                }
            }
        }
        return ids;
    }

    private List<TransactionEntry> expectedOrder(List<Integer> ids) {
        List<TransactionEntry> all = new ArrayList<>();
        for (int id : ids) {
            all.addAll(ledgerMapper.findAllTransactionsByAccount(id, 1_000));
        }
        all.sort(Comparator.comparingLong(TransactionEntry::getPostingId).reversed());
        return all;
    }

    @Test
    void mergedHistory_pagesAcrossThreeAccountsInPostingOrder() {
        List<Integer> ids = seedThreeAccounts();
        List<TransactionEntry> expected = expectedOrder(ids);
        assertThat(expected.size()).isGreaterThan(20);

        for (int limit : new int[] {1, 4, 7, 10}) {
            List<Long> seen = new ArrayList<>();
            for (int offset = 0; offset < expected.size() + limit; offset += limit) {
                Page<TransactionEntry> page = ledgerService.getTransactionHistory(ids, offset, limit);
                int to = Math.min(expected.size(), offset + limit);
                List<TransactionEntry> slice = offset >= to ? List.of() : expected.subList(offset, to);
                assertThat(page.items())
                        .extracting(TransactionEntry::getPostingId)
                        .containsExactlyElementsOf(slice.stream()
                                .map(TransactionEntry::getPostingId)
                                .toList());
                assertThat(page.items())
                        .extracting(TransactionEntry::getAccountId)
                        .containsExactlyElementsOf(slice.stream()
                                .map(TransactionEntry::getAccountId)
                                .toList());
                assertThat(page.totalCount()).isEqualTo(expected.size());
                page.items().forEach(t -> seen.add(t.getPostingId()));
            }
            assertThat(seen)
                    .containsExactlyElementsOf(expected.stream()
                            .map(TransactionEntry::getPostingId)
                            .toList());
        }
    }

    @Test
    void mergedHistory_carriesTransactionColumns() {
        List<Integer> ids = seedThreeAccounts();
        TransactionEntry first =
                ledgerService.getTransactionHistory(ids, 0, 1).items().get(0);
        assertThat(first.getMessage()).isNotNull();
        assertThat(first.getSettlementTime()).isNotNull();
        assertThat(first.getPluginSystem()).isNotNull();
    }

    @Test
    void history_offsetIsBoundedAtTheCommandPageLimit() {
        List<Integer> ids = seedThreeAccounts();

        Page<TransactionEntry> merged = ledgerService.getTransactionHistory(ids, Integer.MAX_VALUE, 10);
        assertThat(merged.items()).isEmpty();
        assertThat(merged.offset()).isEqualTo(LedgerServiceImpl.MAX_HISTORY_OFFSET);
        assertThat(merged.offset()).isEqualTo(99_990);

        Page<TransactionEntry> single = ledgerService.getTransactionHistory(ids.get(0), 5_000_000, 10);
        assertThat(single.items()).isEmpty();
        assertThat(single.offset()).isEqualTo(LedgerServiceImpl.MAX_HISTORY_OFFSET);

        Page<TransactionEntry> inRange = ledgerService.getTransactionHistory(ids, 10, 10);
        assertThat(inRange.offset()).isEqualTo(10);
        assertThat(inRange.items()).hasSize(10);
    }

    @Test
    void mergedHistory_repeatedAccountIdsCountOnce() {
        List<Integer> ids = seedThreeAccounts();
        List<Integer> repeated = new ArrayList<>(ids);
        repeated.addAll(ids);
        repeated.add(ids.get(1));

        Page<TransactionEntry> once = ledgerService.getTransactionHistory(ids, 0, 20);
        Page<TransactionEntry> twice = ledgerService.getTransactionHistory(repeated, 0, 20);

        assertThat(twice.items())
                .extracting(TransactionEntry::getPostingId)
                .containsExactlyElementsOf(once.items().stream()
                        .map(TransactionEntry::getPostingId)
                        .toList());
        assertThat(twice.totalCount()).isEqualTo(once.totalCount());
    }

    @Test
    void history_pageSizeIsBounded() {
        List<Integer> ids = seedThreeAccounts();
        Page<TransactionEntry> merged = ledgerService.getTransactionHistory(ids, 0, Integer.MAX_VALUE);
        assertThat(merged.limit()).isEqualTo(LedgerServiceImpl.MAX_HISTORY_LIMIT);
        assertThat(merged.items()).hasSizeLessThanOrEqualTo(LedgerServiceImpl.MAX_HISTORY_LIMIT);
        assertThat(merged.items()).hasSize(merged.totalCount());

        Page<TransactionEntry> single = ledgerService.getTransactionHistory(ids.get(0), 0, Integer.MAX_VALUE);
        assertThat(single.limit()).isEqualTo(LedgerServiceImpl.MAX_HISTORY_LIMIT);
    }

    @Test
    void mergedHistory_deepOffsetWithLargeLimitDoesNotOverflowTheBound() {
        List<Integer> ids = seedThreeAccounts();
        Page<TransactionEntry> page = ledgerService.getTransactionHistory(ids, Integer.MAX_VALUE, 100);
        assertThat(page.items()).isEmpty();
        assertThat(ledgerMapperBound(ids, Integer.MAX_VALUE, 100)).isEmpty();
    }

    private List<TransactionEntry> ledgerMapperBound(List<Integer> ids, int offset, int limit) {
        return ledgerMapper.findTransactionsByAccounts(ids, limit, offset);
    }
}
