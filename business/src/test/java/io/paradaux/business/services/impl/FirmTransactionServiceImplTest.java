package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.services.FirmService;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.ExceedsLimitException;
import io.paradaux.hibernia.framework.exceptions.KeyedException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountMember;
import io.paradaux.treasury.model.economy.TransactionEntry;
import io.paradaux.treasury.model.economy.TransferRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FirmTransactionServiceImplTest {

    @Mock
    FirmService firms;

    @Mock
    TreasuryApi treasury;

    @Mock
    FirmAccountsMapper firmAccounts;

    @Mock
    io.paradaux.business.services.FirmPlayerService players;

    private FirmTransactionServiceImpl svc;

    private final UUID player = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        svc = new FirmTransactionServiceImpl(firms, treasury, firmAccounts, players);
        // By default a firm's default account is still owned/live; staleness tests
        // override this with a specific false stub.
        lenient().when(firmAccounts.isFirmAccount(anyInt(), anyInt())).thenReturn(true);
    }

    private Firm firm(int id, Integer defaultAccountId) {
        Firm f = new Firm();
        f.setFirmId(id);
        f.setProprietorUuid(UUID.randomUUID().toString());
        f.setDefaultAccountId(defaultAccountId);
        return f;
    }

    private Firm namedFirm(int id, Integer defaultAccountId, String displayName) {
        Firm f = firm(id, defaultAccountId);
        f.setDisplayName(displayName);
        return f;
    }

    // ---------- resolveAccountId ----------

    @Test
    void getFirmBalance_usesDefaultAccount() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getBalanceByAccountId(100)).thenReturn(new BigDecimal("50.00"));
        assertThat(svc.getFirmBalance(1)).isEqualByComparingTo("50.00");
    }

    @Test
    void getFirmBalance_unsetDefault_selfHealsToSurvivingAccount() {
        when(firms.getFirmById(1)).thenReturn(firm(1, null));
        when(firmAccounts.getAnyAccountId(1)).thenReturn(200);
        when(treasury.getBalanceByAccountId(200)).thenReturn(new BigDecimal("12"));
        assertThat(svc.getFirmBalance(1)).isEqualByComparingTo("12");
        // The unset default is re-pointed at the surviving account and persisted.
        verify(firms).updateDefaultAccount(1, 200);
    }

    @Test
    void getFirmBalance_staleDefault_selfHealsToSurvivingAccount() {
        // Default points at account 100, but the firm no longer owns it (archived/removed).
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firmAccounts.isFirmAccount(1, 100)).thenReturn(false);
        when(firmAccounts.getAnyAccountId(1)).thenReturn(200);
        when(treasury.getBalanceByAccountId(200)).thenReturn(new BigDecimal("7"));
        assertThat(svc.getFirmBalance(1)).isEqualByComparingTo("7");
        verify(firms).updateDefaultAccount(1, 200);
    }

    @Test
    void getFirmBalance_throwsWhenFirmHasNoAccount() {
        when(firms.getFirmById(1)).thenReturn(firm(1, null));
        when(firmAccounts.getAnyAccountId(1)).thenReturn(null);
        // The missing-account condition is a distinct semantic exception carrying its
        // own message key so the player learns the real cause (behaviour/0001).
        assertThatThrownBy(() -> svc.getFirmBalance(1))
                .isInstanceOf(NotFoundException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.no-account");
    }

    @Test
    void getFirmBalance_throwsForUnknownFirm() {
        when(firms.getFirmById(1)).thenReturn(null);
        assertThatThrownBy(() -> svc.getFirmBalance(1)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void getFormattedBalance_delegates() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getBalanceByAccountId(100)).thenReturn(new BigDecimal("1.00"));
        when(treasury.formatAmount(new BigDecimal("1.00"))).thenReturn("$1.00");
        assertThat(svc.getFormattedBalance(1)).isEqualTo("$1.00");
    }

    @Test
    void getTransactions_clampsPagination() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Page<TransactionEntry> page = new Page<>(List.of(), 0, 0, 10);
        when(treasury.getTransactionHistory(100, 0, 10)).thenReturn(page);
        assertThat(svc.getTransactions(1, 0, 0)).isSameAs(page);
    }

    @Test
    void getTransactions_paginates() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Page<TransactionEntry> page = new Page<>(List.of(), 0, 20, 10);
        when(treasury.getTransactionHistory(100, 20, 10)).thenReturn(page);
        assertThat(svc.getTransactions(1, 3, 10)).isSameAs(page);
    }

    // ---------- deposit ----------

    @Test
    void deposit_rejectsNonPositive() {
        // Invalid amount surfaces as BadCommandException keyed to the invalid-amount message.
        assertThatThrownBy(() -> svc.deposit(1, player, BigDecimal.ZERO))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.invalid-amount");
        assertThatThrownBy(() -> svc.deposit(1, player, new BigDecimal("-1")))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.invalid-amount");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "0.001",
                "10.005", // sub-cent: rejected, never rounded
                "1.00050", // a European "1.000,50" after the framework strips the comma
                "100000000000000000", // beyond DECIMAL(19,2)
                "1e999999999",
                "-0.01",
            })
    void everyMoneyMovement_rejectsSubCentAndOutOfRangeAmounts_beforeTouchingTheLedger(String raw) {
        BigDecimal amount = new BigDecimal(raw);
        lenient().when(firmAccounts.isFirmAccount(1, 100)).thenReturn(true);
        lenient().when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        List<ThrowingCallable> movements = List.of(
                () -> svc.deposit(1, player, amount),
                () -> svc.withdraw(1, player, amount),
                () -> svc.depositToAccount(1, 100, player, amount),
                () -> svc.withdrawFromAccount(1, 100, player, amount),
                () -> svc.payIntoFirm(1, player, amount));
        for (ThrowingCallable movement : movements) {
            assertThatThrownBy(movement)
                    .isInstanceOf(BadCommandException.class)
                    .extracting(e -> ((KeyedException) e).messageKey())
                    .isEqualTo("business.finance.invalid-amount");
        }
        verify(treasury, never()).hasFunds(anyInt(), any());
        verify(treasury, never()).transfer(any());
    }

    @Test
    void deposit_insufficientPersonalFunds_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(false);
        assertThatThrownBy(() -> svc.deposit(1, player, BigDecimal.ONE))
                .isInstanceOf(ExceedsLimitException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.insufficient-personal");
    }

    @Test
    void deposit_firmHasNoAccount_reportsNoAccountNotInsufficientFunds() {
        // behaviour/0001: a firm with no usable Treasury account must report the real
        // cause (no-account) rather than misreporting "insufficient personal funds".
        // resolveAccountId runs before the funds check, so no funds stubbing is needed.
        when(firms.getFirmById(1)).thenReturn(firm(1, null));
        when(firmAccounts.getAnyAccountId(1)).thenReturn(null);
        assertThatThrownBy(() -> svc.deposit(1, player, BigDecimal.ONE))
                .isInstanceOf(NotFoundException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.no-account");
    }

    @Test
    void payIntoFirm_firmHasNoAccount_reportsNoAccountNotInsufficientFunds() {
        // behaviour/0001: /firm pay into a firm with no usable account reports no-account.
        when(firms.getFirmById(1)).thenReturn(firm(1, null));
        when(firmAccounts.getAnyAccountId(1)).thenReturn(null);
        assertThatThrownBy(() -> svc.payIntoFirm(1, player, BigDecimal.ONE))
                .isInstanceOf(NotFoundException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.no-account");
    }

    @Test
    void deposit_noAccess_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(true);
        when(treasury.canAccessAccount(player, 100)).thenReturn(false);
        assertThatThrownBy(() -> svc.deposit(1, player, BigDecimal.ONE))
                .isInstanceOf(NoPermissionException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.general.no-permission");
    }

    @Test
    void deposit_buildsTransferAndReturnsId() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(42L);

        long txnId = svc.deposit(1, player, BigDecimal.TEN);
        assertThat(txnId).isEqualTo(42L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(7);
        assertThat(req.getValue().toAccountId()).isEqualTo(100);
        assertThat(req.getValue().amount()).isEqualByComparingTo("10");
        assertThat(req.getValue().initiator()).isEqualTo(player);
        assertThat(req.getValue().authorizer()).isNull();
        assertThat(req.getValue().message()).isEqualTo("Business deposit");
    }

    @Test
    void deposit_withMemo_recordsItAsReason() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(42L);

        svc.deposit(1, player, BigDecimal.TEN, "  payroll   top-up ");

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        // Memo is whitespace-collapsed and trimmed before being appended.
        assertThat(req.getValue().message()).isEqualTo("Business deposit: payroll top-up");
    }

    @Test
    void deposit_withBlankMemo_fallsBackToDefaultReason() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(42L);

        svc.deposit(1, player, BigDecimal.TEN, "   ");

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().message()).isEqualTo("Business deposit");
    }

    @Test
    void deposit_withOverlongMemo_capsReasonAt255() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(42L);

        svc.deposit(1, player, BigDecimal.TEN, "x".repeat(400));

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().message()).hasSize(255).startsWith("Business deposit: ");
    }

    // ---------- withdraw ----------

    @Test
    void withdraw_rejectsNonPositive() {
        assertThatThrownBy(() -> svc.withdraw(1, player, BigDecimal.ZERO))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.invalid-amount");
    }

    @Test
    void withdraw_noAccessThrows() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account business = Account.builder().accountId(100).build();
        Account personal = Account.builder().accountId(7).build();
        when(treasury.getAccountById(100)).thenReturn(business);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.canAccessAccount(player, 100)).thenReturn(false);
        assertThatThrownBy(() -> svc.withdraw(1, player, BigDecimal.ONE))
                .isInstanceOf(NoPermissionException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.general.no-permission");
    }

    @Test
    void withdraw_insufficientBusinessFundsThrows() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account business = Account.builder().accountId(100).build();
        Account personal = Account.builder().accountId(7).build();
        when(treasury.getAccountById(100)).thenReturn(business);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(false);
        assertThatThrownBy(() -> svc.withdraw(1, player, BigDecimal.ONE))
                .isInstanceOf(ExceedsLimitException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.insufficient-business");
    }

    @Test
    void withdraw_authorizerRequired_andPlayerIsAuthorizer() {
        Firm f = firm(1, 100);
        when(firms.getFirmById(1)).thenReturn(f);

        Account business =
                Account.builder().accountId(100).requiresAuthorization(true).build();
        Account personal = Account.builder().accountId(7).build();

        when(treasury.getAccountById(100)).thenReturn(business);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(List.of(new AccountMember(100, player, player, Instant.EPOCH)));
        when(treasury.transfer(any())).thenReturn(11L);

        long txnId = svc.withdraw(1, player, BigDecimal.ONE);
        assertThat(txnId).isEqualTo(11L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().authorizer()).isEqualTo(player);
    }

    @Test
    void withdraw_authorizerRequired_butPlayerIsNot_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account business =
                Account.builder().accountId(100).requiresAuthorization(true).build();
        Account personal = Account.builder().accountId(7).build();

        when(treasury.getAccountById(100)).thenReturn(business);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(List.of());

        assertThatThrownBy(() -> svc.withdraw(1, player, BigDecimal.ONE))
                .isInstanceOf(NoPermissionException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.not-authorizer");
    }

    @Test
    void withdraw_noAuthorizationRequired_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account business =
                Account.builder().accountId(100).requiresAuthorization(false).build();
        Account personal = Account.builder().accountId(7).build();

        when(treasury.getAccountById(100)).thenReturn(business);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(8L);

        assertThat(svc.withdraw(1, player, BigDecimal.ONE)).isEqualTo(8L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().authorizer()).isNull();
    }

    // ---------- aggregate ----------

    @Test
    void getAggregateBalance_zeroWhenNoAccounts() {
        // A firm with no live accounts (e.g. disbanded) reads as zero rather than throwing,
        // so /firm info, the disband prompt, and the public API don't crash.
        when(firmAccounts.listAccountsByFirm(1)).thenReturn(List.of());
        when(treasury.getBalancesByIds(List.of())).thenReturn(Map.of());
        assertThat(svc.getAggregateBalance(1)).isEqualByComparingTo("0");
    }

    @Test
    void getAggregateBalance_sumsAccounts() {
        when(firmAccounts.listAccountsByFirm(1))
                .thenReturn(List.of(new FirmAccount(1, 10, null), new FirmAccount(1, 11, null)));
        // One batch read instead of one IPC per account (ADT-36).
        when(treasury.getBalancesByIds(List.of(10, 11)))
                .thenReturn(Map.of(10, new BigDecimal("5"), 11, new BigDecimal("3")));
        assertThat(svc.getAggregateBalance(1)).isEqualByComparingTo("8");
    }

    @Test
    void getFormattedAggregateBalance_delegates() {
        when(firmAccounts.listAccountsByFirm(1)).thenReturn(List.of(new FirmAccount(1, 10, null)));
        when(treasury.getBalancesByIds(List.of(10))).thenReturn(Map.of(10, new BigDecimal("5")));
        when(treasury.formatAmount(new BigDecimal("5"))).thenReturn("$5");
        assertThat(svc.getFormattedAggregateBalance(1)).isEqualTo("$5");
    }

    @Test
    void getAggregateTransactions_emptyAccountsReturnsEmptyPage() {
        when(firmAccounts.listAccountsByFirm(1)).thenReturn(List.of());
        when(treasury.getTransactionHistory(List.of(), 0, 10)).thenReturn(new Page<>(List.of(), 0, 0, 10));
        Page<TransactionEntry> p = svc.getAggregateTransactions(1, 1, 10);
        assertThat(p.items()).isEmpty();
        assertThat(p.totalCount()).isZero();
    }

    @Test
    void getAggregateTransactions_delegatesToTreasuryMergedQuery() {
        // Merging/sorting/total now happen Treasury-side (ADT-36); the service just
        // collects the account ids and forwards the computed offset. page/pageSize
        // below 1 are clamped to 1 and 10.
        when(firmAccounts.listAccountsByFirm(1))
                .thenReturn(List.of(new FirmAccount(1, 10, null), new FirmAccount(1, 11, null)));
        TransactionEntry late = txn(2L, Instant.parse("2025-12-01T00:00:00Z"));
        TransactionEntry early = txn(1L, Instant.parse("2025-01-01T00:00:00Z"));
        Page<TransactionEntry> merged = new Page<>(List.of(late, early), 2, 0, 10);
        when(treasury.getTransactionHistory(List.of(10, 11), 0, 10)).thenReturn(merged);

        Page<TransactionEntry> p = svc.getAggregateTransactions(1, 0, 0);
        assertThat(p).isSameAs(merged);
        assertThat(p.items()).extracting(TransactionEntry::getPostingId).containsExactly(2L, 1L);
    }

    @Test
    void getAggregateTransactions_forwardsComputedOffset() {
        when(firmAccounts.listAccountsByFirm(1)).thenReturn(List.of(new FirmAccount(1, 10, null)));
        Page<TransactionEntry> empty = new Page<>(List.of(), 1, 40, 10);
        // page 5, pageSize 10 → offset (5-1)*10 = 40.
        when(treasury.getTransactionHistory(List.of(10), 40, 10)).thenReturn(empty);
        Page<TransactionEntry> p = svc.getAggregateTransactions(1, 5, 10);
        assertThat(p.items()).isEmpty();
    }

    @Test
    void getAggregateTransactions_hugePageKeepsTheOffsetNonNegative() {
        when(firmAccounts.listAccountsByFirm(1)).thenReturn(List.of(new FirmAccount(1, 10, null)));
        Page<TransactionEntry> empty = new Page<>(List.of(), 1, Integer.MAX_VALUE, 10);
        when(treasury.getTransactionHistory(List.of(10), Integer.MAX_VALUE, 10)).thenReturn(empty);
        assertThat(svc.getAggregateTransactions(1, Integer.MAX_VALUE, 10)).isSameAs(empty);
    }

    @Test
    void getTransactions_hugePageKeepsTheOffsetNonNegative() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Page<TransactionEntry> empty = new Page<>(List.of(), 0, Integer.MAX_VALUE, 10);
        when(treasury.getTransactionHistory(100, Integer.MAX_VALUE, 10)).thenReturn(empty);
        assertThat(svc.getTransactions(1, Integer.MAX_VALUE, 10)).isSameAs(empty);
    }

    @Test
    void getAccountTransactions_hugePageKeepsTheOffsetNonNegative() {
        // Same clamp as the aggregate path.
        assertThat(FirmTransactionServiceImpl.offsetOf(Integer.MAX_VALUE, 10)).isEqualTo(Integer.MAX_VALUE);
        assertThat(FirmTransactionServiceImpl.offsetOf(3, 10)).isEqualTo(20);
    }

    // ---------- firm balance leaderboard (/firm baltop) ----------

    @Test
    void getFirmBalanceTop_ranksFirmsByCollectiveBalanceDescending() {
        when(firms.listAllActiveFirms()).thenReturn(List.of(namedFirm(1, 10, "Acme"), namedFirm(2, 20, "Globex")));
        // Acme owns accounts 10 (+ a second account 11); Globex owns 20.
        when(firmAccounts.listActiveAccountLinks())
                .thenReturn(List.of(
                        new FirmAccount(1, 10, null), new FirmAccount(1, 11, null), new FirmAccount(2, 20, null)));
        when(treasury.getBalancesByIds(List.of(10, 11, 20)))
                .thenReturn(Map.of(10, new BigDecimal("100"), 11, new BigDecimal("50"), 20, new BigDecimal("200")));

        Page<io.paradaux.business.model.FirmBalanceEntry> page = svc.getFirmBalanceTop(1, 10);

        assertThat(page.totalCount()).isEqualTo(2);
        // Globex (200) outranks Acme (100+50=150) despite being created later.
        assertThat(page.items()).extracting(e -> e.displayName()).containsExactly("Globex", "Acme");
        assertThat(page.items().get(0).balance()).isEqualByComparingTo("200");
        assertThat(page.items().get(1).balance()).isEqualByComparingTo("150");
    }

    @Test
    void getFirmBalanceTop_includesFirmWithNoAccountsAtZero() {
        when(firms.listAllActiveFirms()).thenReturn(List.of(namedFirm(1, 10, "Acme"), namedFirm(2, null, "Empty")));
        when(firmAccounts.listActiveAccountLinks()).thenReturn(List.of(new FirmAccount(1, 10, null)));
        when(treasury.getBalancesByIds(List.of(10))).thenReturn(Map.of(10, new BigDecimal("5")));

        Page<io.paradaux.business.model.FirmBalanceEntry> page = svc.getFirmBalanceTop(1, 10);

        assertThat(page.items()).extracting(e -> e.displayName()).containsExactly("Acme", "Empty");
        assertThat(page.items().get(1).balance()).isEqualByComparingTo("0");
    }

    @Test
    void getFirmBalanceTop_missingBalanceRowCountsAsZero() {
        when(firms.listAllActiveFirms()).thenReturn(List.of(namedFirm(1, 10, "Acme")));
        when(firmAccounts.listActiveAccountLinks())
                .thenReturn(List.of(new FirmAccount(1, 10, null), new FirmAccount(1, 11, null)));
        // Account 11 has no materialized balance row → treated as zero, not an NPE.
        when(treasury.getBalancesByIds(List.of(10, 11))).thenReturn(Map.of(10, new BigDecimal("7")));

        Page<io.paradaux.business.model.FirmBalanceEntry> page = svc.getFirmBalanceTop(1, 10);
        assertThat(page.items().get(0).balance()).isEqualByComparingTo("7");
    }

    @Test
    void getFirmBalanceTop_paginatesAndClampsBelowOne() {
        // Three firms, page size 2 → page 2 holds the third. page/pageSize < 1 clamp to 1/10.
        when(firms.listAllActiveFirms())
                .thenReturn(List.of(namedFirm(1, 10, "A"), namedFirm(2, 20, "B"), namedFirm(3, 30, "C")));
        when(firmAccounts.listActiveAccountLinks())
                .thenReturn(List.of(
                        new FirmAccount(1, 10, null), new FirmAccount(2, 20, null), new FirmAccount(3, 30, null)));
        when(treasury.getBalancesByIds(List.of(10, 20, 30)))
                .thenReturn(Map.of(10, new BigDecimal("30"), 20, new BigDecimal("20"), 30, new BigDecimal("10")));

        Page<io.paradaux.business.model.FirmBalanceEntry> p2 = svc.getFirmBalanceTop(2, 2);
        assertThat(p2.totalCount()).isEqualTo(3);
        assertThat(p2.offset()).isEqualTo(2);
        assertThat(p2.items()).extracting(e -> e.displayName()).containsExactly("C");
        assertThat(p2.hasMore()).isFalse();

        // page 0 / size 0 → clamps to page 1, size 10: all three, highest first.
        Page<io.paradaux.business.model.FirmBalanceEntry> clamped = svc.getFirmBalanceTop(0, 0);
        assertThat(clamped.items()).extracting(e -> e.displayName()).containsExactly("A", "B", "C");
    }

    @Test
    void getFirmBalanceTop_offsetPastEndReturnsEmptyPageWithTotal() {
        when(firms.listAllActiveFirms()).thenReturn(List.of(namedFirm(1, 10, "Acme")));
        when(firmAccounts.listActiveAccountLinks()).thenReturn(List.of(new FirmAccount(1, 10, null)));
        when(treasury.getBalancesByIds(List.of(10))).thenReturn(Map.of(10, new BigDecimal("5")));

        Page<io.paradaux.business.model.FirmBalanceEntry> page = svc.getFirmBalanceTop(5, 10);
        assertThat(page.items()).isEmpty();
        assertThat(page.totalCount()).isEqualTo(1);
    }

    @Test
    void getFirmBalanceTop_noFirmsReturnsEmptyPage() {
        when(firms.listAllActiveFirms()).thenReturn(List.of());
        when(firmAccounts.listActiveAccountLinks()).thenReturn(List.of());
        when(treasury.getBalancesByIds(List.of())).thenReturn(Map.of());

        Page<io.paradaux.business.model.FirmBalanceEntry> page = svc.getFirmBalanceTop(1, 10);
        assertThat(page.items()).isEmpty();
        assertThat(page.totalCount()).isZero();
    }

    @Test
    void formatAmount_delegatesToTreasury() {
        when(treasury.formatAmount(new BigDecimal("12.50"))).thenReturn("$12.50");
        assertThat(svc.formatAmount(new BigDecimal("12.50"))).isEqualTo("$12.50");
    }

    private TransactionEntry txn(long id, Instant when) {
        TransactionEntry e =
                TransactionEntry.builder().postingId(id).settlementTime(when).build();
        return e;
    }

    // ---------- per-account methods ----------

    @Test
    void getAccountBalance_validatesOwnership() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(false);
        assertThatThrownBy(() -> svc.getAccountBalance(1, 99))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.foreign-account");
    }

    @Test
    void getAccountBalance_returnsTreasuryBalance() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getBalanceByAccountId(99)).thenReturn(new BigDecimal("3"));
        assertThat(svc.getAccountBalance(1, 99)).isEqualByComparingTo("3");
    }

    @Test
    void getFormattedAccountBalance_delegates() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getBalanceByAccountId(99)).thenReturn(new BigDecimal("3"));
        when(treasury.formatAmount(new BigDecimal("3"))).thenReturn("$3");
        assertThat(svc.getFormattedAccountBalance(1, 99)).isEqualTo("$3");
    }

    @Test
    void getAccountTransactions_paginates() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        Page<TransactionEntry> page = new Page<>(List.of(), 0, 20, 10);
        when(treasury.getTransactionHistory(99, 20, 10)).thenReturn(page);
        assertThat(svc.getAccountTransactions(1, 99, 3, 10)).isSameAs(page);
    }

    @Test
    void depositToAccount_rejectsForeignAccount() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(false);
        assertThatThrownBy(() -> svc.depositToAccount(1, 99, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.foreign-account");
    }

    @Test
    void depositToAccount_succeeds() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        Account business = Account.builder().accountId(99).isArchived(false).build();
        when(treasury.getAccountById(99)).thenReturn(business);
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(true);
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(99L);
        assertThat(svc.depositToAccount(1, 99, player, BigDecimal.ONE)).isEqualTo(99L);
    }

    @Test
    void depositToAccount_archived_throws() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        Account business = Account.builder().accountId(99).isArchived(true).build();
        when(treasury.getAccountById(99)).thenReturn(business);
        assertThatThrownBy(() -> svc.depositToAccount(1, 99, player, BigDecimal.ONE))
                .isInstanceOf(ConflictException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.archived");
    }

    @Test
    void withdrawFromAccount_rejectsForeignAccount() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(false);
        assertThatThrownBy(() -> svc.withdrawFromAccount(1, 99, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.foreign-account");
    }

    @Test
    void withdrawFromAccount_succeedsWithoutAuthorization() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        Account business =
                Account.builder().accountId(99).requiresAuthorization(false).build();
        Account personal = Account.builder().accountId(7).build();
        when(treasury.getAccountById(99)).thenReturn(business);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(100L);

        assertThat(svc.withdrawFromAccount(1, 99, player, BigDecimal.ONE)).isEqualTo(100L);
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 101})
    void accountTransfer_rejectsEitherForeignAccount(int foreignId) {
        when(firmAccounts.isFirmAccount(1, foreignId)).thenReturn(false);
        assertThatThrownBy(() -> svc.transferBetweenAccounts(1, 100, 101, player, BigDecimal.ONE, null))
                .isInstanceOf(BadCommandException.class);
        verify(treasury, never()).transfer(any());
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 101})
    void accountTransfer_rejectsEitherArchivedAccount(int archivedId) {
        when(treasury.getAccountById(100)).thenReturn(account(100, archivedId == 100, false));
        if (archivedId == 101) {
            when(treasury.getAccountById(101)).thenReturn(account(101, true, false));
        }
        assertThatThrownBy(() -> svc.transferBetweenAccounts(1, 100, 101, player, BigDecimal.ONE, null))
                .isInstanceOf(ConflictException.class);
        verify(treasury, never()).transfer(any());
    }

    @Test
    void accountTransfer_memberWithoutSourceAuthorizationCannotSpend() {
        when(treasury.getAccountById(100)).thenReturn(account(100, false, true));
        when(treasury.getAccountById(101)).thenReturn(account(101, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(List.of());
        assertThatThrownBy(() -> svc.transferBetweenAccounts(1, 100, 101, player, BigDecimal.ONE, null))
                .isInstanceOf(NoPermissionException.class);
        verify(treasury, never()).transfer(any());
        verify(treasury, never()).resolveOrCreatePersonal(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.001", "1e999999999"})
    void accountTransfer_rejectsInvalidAmounts(String amount) {
        assertThatThrownBy(() -> svc.transferBetweenAccounts(1, 100, 101, player, new BigDecimal(amount), null))
                .isInstanceOf(BadCommandException.class);
        verify(treasury, never()).transfer(any());
    }

    // ---------- payIntoFirm / payIntoAccount (player -> business) ----------

    private Account account(int id, boolean archived, boolean requiresAuth) {
        Account a = Account.builder()
                .accountId(id)
                .isArchived(archived)
                .requiresAuthorization(requiresAuth)
                .build();
        return a;
    }

    @Test
    void payIntoFirm_rejectsNonPositive() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        assertThatThrownBy(() -> svc.payIntoFirm(1, player, BigDecimal.ZERO))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.invalid-amount");
    }

    @Test
    void payIntoFirm_insufficientPersonalFunds_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(false);
        assertThatThrownBy(() -> svc.payIntoFirm(1, player, BigDecimal.ONE))
                .isInstanceOf(ExceedsLimitException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.insufficient-personal");
    }

    @Test
    void payIntoFirm_succeeds_noAccessCheckOnPayer() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(55L);

        assertThat(svc.payIntoFirm(1, player, BigDecimal.TEN)).isEqualTo(55L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(7);
        assertThat(req.getValue().toAccountId()).isEqualTo(100);
        assertThat(req.getValue().initiator()).isEqualTo(player);
        assertThat(req.getValue().authorizer()).isNull();
    }

    @Test
    void publicPaymentPreservesMemoWithoutRequiringDestinationAccess() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);

        svc.payIntoFirm(1, player, BigDecimal.TEN, "Invoice 42");

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(7);
        assertThat(req.getValue().toAccountId()).isEqualTo(100);
        assertThat(req.getValue().amount()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(req.getValue().message()).endsWith(": Invoice 42");
        verify(treasury, never()).canAccessAccount(any(), anyInt());
    }

    @Test
    void payIntoAccount_rejectsForeignAccount() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(false);
        assertThatThrownBy(() -> svc.payIntoAccount(1, 99, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.foreign-account");
    }

    @Test
    void payIntoAccount_archived_throws() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, true, false));
        assertThatThrownBy(() -> svc.payIntoAccount(1, 99, player, BigDecimal.ONE))
                .isInstanceOf(ConflictException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.archived");
    }

    @Test
    void payIntoAccount_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        Account personal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal);
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(66L);
        assertThat(svc.payIntoAccount(1, 99, player, BigDecimal.ONE)).isEqualTo(66L);
    }

    // ---------- payPlayer / payPlayerFromAccount (business -> player) ----------

    private final UUID target = UUID.randomUUID();

    @Test
    void payPlayer_noAccess_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account targetPersonal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(targetPersonal);
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(false);
        assertThatThrownBy(() -> svc.payPlayer(1, target, player, BigDecimal.ONE))
                .isInstanceOf(NoPermissionException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.general.no-permission");
    }

    @Test
    void payPlayer_insufficientBusinessFunds_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account targetPersonal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(targetPersonal);
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(false);
        assertThatThrownBy(() -> svc.payPlayer(1, target, player, BigDecimal.ONE))
                .isInstanceOf(ExceedsLimitException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.insufficient-business");
    }

    @Test
    void payPlayer_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account targetPersonal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(targetPersonal);
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(77L);

        assertThat(svc.payPlayer(1, target, player, BigDecimal.TEN)).isEqualTo(77L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(100);
        assertThat(req.getValue().toAccountId()).isEqualTo(7);
        assertThat(req.getValue().initiator()).isEqualTo(player);
    }

    @Test
    void payPlayer_authorizerRequired_isAuthorizer_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account targetPersonal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(targetPersonal);
        when(treasury.getAccountById(100)).thenReturn(account(100, false, true));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(List.of(new AccountMember(100, player, player, Instant.EPOCH)));
        when(treasury.transfer(any())).thenReturn(78L);

        assertThat(svc.payPlayer(1, target, player, BigDecimal.ONE)).isEqualTo(78L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().authorizer()).isEqualTo(player);
    }

    @Test
    void payPlayer_authorizerRequired_notAuthorizer_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Account targetPersonal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(targetPersonal);
        when(treasury.getAccountById(100)).thenReturn(account(100, false, true));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(List.of());
        assertThatThrownBy(() -> svc.payPlayer(1, target, player, BigDecimal.ONE))
                .isInstanceOf(NoPermissionException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.not-authorizer");
    }

    @Test
    void payPlayerFromAccount_rejectsForeignAccount() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(false);
        assertThatThrownBy(() -> svc.payPlayerFromAccount(1, 99, target, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.foreign-account");
    }

    @Test
    void payPlayerFromAccount_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        Account targetPersonal = Account.builder().accountId(7).build();
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(targetPersonal);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(79L);
        assertThat(svc.payPlayerFromAccount(1, 99, target, player, BigDecimal.ONE))
                .isEqualTo(79L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void payAccount_recordsExactAccountsActorAuthorizationAndMemo(boolean useDefault) {
        int source = useDefault ? 100 : 99;
        when(firms.getFirmById(1)).thenReturn(namedFirm(1, 100, "Acme"));
        when(firmAccounts.isFirmAccount(1, 200)).thenReturn(false);
        when(treasury.getAccountById(source)).thenReturn(account(source, false, true));
        when(treasury.canAccessAccount(player, source)).thenReturn(true);
        when(treasury.hasFunds(source, BigDecimal.TEN)).thenReturn(true);
        when(treasury.getAuthorizers(source)).thenReturn(authorizers(source, player));
        when(treasury.transfer(any())).thenReturn(82L);

        assertThat(svc.payAccount(
                        1,
                        useDefault ? null : 99,
                        account(200, false, false),
                        player,
                        BigDecimal.TEN,
                        "  permit   fee "))
                .isEqualTo(82L);

        var request = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(request.capture());
        var payment = request.getValue();
        assertThat(payment.fromAccountId()).isEqualTo(source);
        assertThat(payment.toAccountId()).isEqualTo(200);
        assertThat(payment.amount()).isEqualByComparingTo("10.00");
        assertThat(payment.initiator()).isEqualTo(player);
        assertThat(payment.authorizer()).isEqualTo(player);
        assertThat(payment.message()).isEqualTo("Business payment: Acme #" + source + " -> account #200: permit fee");
    }

    @Test
    void payAccount_rejectsForeignSourcesAndInternalPayments() {
        when(firmAccounts.isFirmAccount(1, 200)).thenReturn(false);
        assertKeyed(
                () -> svc.payAccount(1, 200, account(99, false, false), player, BigDecimal.ONE, null),
                BadCommandException.class,
                "business.finance.foreign-account");
        for (int id : new int[] {99, 100}) {
            assertKeyed(
                    () -> svc.payAccount(1, 99, account(id, false, false), player, BigDecimal.ONE, null),
                    BadCommandException.class,
                    "business.finance.pay.same-firm");
        }
        verify(treasury, never()).transfer(any());
    }

    @Test
    void payAccount_requiresLiveAccountsAccessFundsAndAuthorization() {
        when(firmAccounts.isFirmAccount(1, 200)).thenReturn(false);
        assertKeyed(
                () -> svc.payAccount(1, 99, account(200, true, false), player, BigDecimal.ONE, null),
                ConflictException.class,
                "business.finance.archived");
        ThrowingCallable pay = () -> svc.payAccount(1, 99, account(200, false, false), player, BigDecimal.ONE, null);
        assertKeyed(pay, NotFoundException.class, "business.finance.no-account");
        when(treasury.getAccountById(99)).thenReturn(account(99, true, false));
        assertKeyed(pay, ConflictException.class, "business.finance.archived");
        when(treasury.getAccountById(99)).thenReturn(account(99, false, true));
        assertKeyed(pay, NoPermissionException.class, "business.general.no-permission");
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        assertKeyed(pay, ExceedsLimitException.class, "business.finance.insufficient-business");
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        assertKeyed(pay, NoPermissionException.class, "business.finance.not-authorizer");
        verify(treasury, never()).transfer(any());
    }

    // ---------- payFirm / payFirmFromAccount (business -> business) ----------

    @Test
    void payFirm_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firms.getFirmById(2)).thenReturn(firm(2, 200));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(80L);

        assertThat(svc.payFirm(1, 2, player, BigDecimal.TEN)).isEqualTo(80L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(100);
        assertThat(req.getValue().toAccountId()).isEqualTo(200);
    }

    @Test
    void payFirm_sameAccount_throws() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firms.getFirmById(2)).thenReturn(firm(2, 100));
        assertThatThrownBy(() -> svc.payFirm(1, 2, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.pay.same-firm");
    }

    @Test
    void payFirm_usesDefaultReasonFromFirmNames() {
        when(firms.getFirmById(1)).thenReturn(namedFirm(1, 100, "Acme"));
        when(firms.getFirmById(2)).thenReturn(namedFirm(2, 200, "Globex"));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(80L);

        svc.payFirm(1, 2, player, BigDecimal.TEN);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().message()).isEqualTo("Business payment: Acme -> Globex");
    }

    @Test
    void payFirm_withMemo_appendsSanitizedMemoToReason() {
        when(firms.getFirmById(1)).thenReturn(namedFirm(1, 100, "Acme"));
        when(firms.getFirmById(2)).thenReturn(namedFirm(2, 200, "Globex"));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(80L);

        assertThat(svc.payFirm(1, 2, player, BigDecimal.TEN, "  invoice   42 ")).isEqualTo(80L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        // Memo is whitespace-collapsed and trimmed, then appended after the firm names.
        assertThat(req.getValue().message()).isEqualTo("Business payment: Acme -> Globex: invoice 42");
    }

    @Test
    void payFirm_withBlankMemo_fallsBackToDefaultReason() {
        when(firms.getFirmById(1)).thenReturn(namedFirm(1, 100, "Acme"));
        when(firms.getFirmById(2)).thenReturn(namedFirm(2, 200, "Globex"));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(80L);

        svc.payFirm(1, 2, player, BigDecimal.TEN, "   ");

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().message()).isEqualTo("Business payment: Acme -> Globex");
    }

    @Test
    void payFirmFromAccount_rejectsForeignAccount() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(false);
        assertThatThrownBy(() -> svc.payFirmFromAccount(1, 99, 2, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.foreign-account");
    }

    @Test
    void payFirmFromAccount_sameAccount_throws() {
        when(firmAccounts.isFirmAccount(1, 100)).thenReturn(true);
        when(firms.getFirmById(2)).thenReturn(firm(2, 100));
        assertThatThrownBy(() -> svc.payFirmFromAccount(1, 100, 2, player, BigDecimal.ONE))
                .isInstanceOf(BadCommandException.class)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo("business.finance.pay.same-firm");
    }

    @Test
    void payFirmFromAccount_succeeds() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firms.getFirmById(2)).thenReturn(firm(2, 200));
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(81L);
        assertThat(svc.payFirmFromAccount(1, 99, 2, player, BigDecimal.ONE)).isEqualTo(81L);
    }

    // ---------- authorization gates (mutation-hardening) ----------
    //
    // The "not an authorizer" refusals must be exercised with a NON-empty authorizer
    // list: with an empty list anyMatch never evaluates its predicate, so a predicate
    // that always says "yes" would go unnoticed and any firm member could move money
    // out of an account that requires authorization.

    private final UUID otherAuthorizer = UUID.randomUUID();

    private List<AccountMember> authorizers(int accountId, UUID... members) {
        return java.util.Arrays.stream(members)
                .map(m -> new AccountMember(accountId, m, m, Instant.EPOCH))
                .toList();
    }

    private Account personal(int id) {
        Account a = Account.builder().accountId(id).build();
        return a;
    }

    private static void assertKeyed(ThrowingCallable call, Class<? extends Throwable> type, String key) {
        assertThatThrownBy(call)
                .isInstanceOf(type)
                .extracting(e -> ((KeyedException) e).messageKey())
                .isEqualTo(key);
    }

    @Test
    void withdraw_authorizationRequired_memberWhoIsNotAnAuthorizer_isRefused_andNoMoneyMoves() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, true));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        // Somebody else is an authorizer; the withdrawing member is not.
        when(treasury.getAuthorizers(100)).thenReturn(authorizers(100, otherAuthorizer));

        assertKeyed(
                () -> svc.withdraw(1, player, BigDecimal.TEN),
                NoPermissionException.class,
                "business.finance.not-authorizer");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void withdraw_authorizationRequired_authorizerAmongSeveral_movesExactAmountAsAuthorizer() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, true));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, new BigDecimal("12.34"))).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(authorizers(100, otherAuthorizer, player));
        when(treasury.transfer(any())).thenReturn(12L);

        assertThat(svc.withdraw(1, player, new BigDecimal("12.34"))).isEqualTo(12L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(100);
        assertThat(req.getValue().toAccountId()).isEqualTo(7);
        assertThat(req.getValue().amount()).isEqualByComparingTo("12.34");
        assertThat(req.getValue().initiator()).isEqualTo(player);
        assertThat(req.getValue().authorizer()).isEqualTo(player);
        assertThat(req.getValue().message()).isEqualTo("Business withdrawal");
    }

    @Test
    void withdrawFromAccount_noAccess_isRefused_beforeAnyFundsCheck() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 99)).thenReturn(false);

        assertKeyed(
                () -> svc.withdrawFromAccount(1, 99, player, BigDecimal.ONE),
                NoPermissionException.class,
                "business.general.no-permission");
        verify(treasury, never()).hasFunds(anyInt(), any());
        verify(treasury, never()).transfer(any());
    }

    @Test
    void withdrawFromAccount_insufficientBusinessFunds_isRefused() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.TEN)).thenReturn(false);

        assertKeyed(
                () -> svc.withdrawFromAccount(1, 99, player, BigDecimal.TEN),
                ExceedsLimitException.class,
                "business.finance.insufficient-business");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void withdrawFromAccount_authorizationRequired_memberWhoIsNotAnAuthorizer_isRefused() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, true));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(99)).thenReturn(authorizers(99, otherAuthorizer));

        assertKeyed(
                () -> svc.withdrawFromAccount(1, 99, player, BigDecimal.ONE),
                NoPermissionException.class,
                "business.finance.not-authorizer");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void withdrawFromAccount_authorizationRequired_authorizer_isAllowed_andRecordedAsAuthorizer() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, true));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, new BigDecimal("5.50"))).thenReturn(true);
        when(treasury.getAuthorizers(99)).thenReturn(authorizers(99, otherAuthorizer, player));
        when(treasury.transfer(any())).thenReturn(101L);

        assertThat(svc.withdrawFromAccount(1, 99, player, new BigDecimal("5.50")))
                .isEqualTo(101L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(99);
        assertThat(req.getValue().toAccountId()).isEqualTo(7);
        assertThat(req.getValue().amount()).isEqualByComparingTo("5.50");
        assertThat(req.getValue().initiator()).isEqualTo(player);
        assertThat(req.getValue().authorizer()).isEqualTo(player);
        assertThat(req.getValue().message()).isEqualTo("Business withdrawal");
    }

    @Test
    void withdrawFromAccount_noAuthorizationRequired_skipsAuthorizerLookup_andHasNoAuthorizer() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(100L);

        svc.withdrawFromAccount(1, 99, player, BigDecimal.ONE);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().authorizer()).isNull();
        verify(treasury, never()).getAuthorizers(anyInt());
    }

    // ---------- depositToAccount refusals ----------

    @Test
    void depositToAccount_archived_isRefused_beforeTouchingThePlayersFunds() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, true, false));

        assertKeyed(
                () -> svc.depositToAccount(1, 99, player, BigDecimal.ONE),
                ConflictException.class,
                "business.finance.archived");
        verify(treasury, never()).hasFunds(anyInt(), any());
        verify(treasury, never()).transfer(any());
    }

    @Test
    void depositToAccount_insufficientPersonalFunds_isRefused() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(false);

        assertKeyed(
                () -> svc.depositToAccount(1, 99, player, BigDecimal.TEN),
                ExceedsLimitException.class,
                "business.finance.insufficient-personal");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void depositToAccount_noAccess_isRefused() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.hasFunds(7, BigDecimal.TEN)).thenReturn(true);
        when(treasury.canAccessAccount(player, 99)).thenReturn(false);

        assertKeyed(
                () -> svc.depositToAccount(1, 99, player, BigDecimal.TEN),
                NoPermissionException.class,
                "business.general.no-permission");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void depositToAccount_buildsExactTransfer() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, false));
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.hasFunds(7, new BigDecimal("3.21"))).thenReturn(true);
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(5L);

        assertThat(svc.depositToAccount(1, 99, player, new BigDecimal("3.21"))).isEqualTo(5L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(7);
        assertThat(req.getValue().toAccountId()).isEqualTo(99);
        assertThat(req.getValue().amount()).isEqualByComparingTo("3.21");
        assertThat(req.getValue().initiator()).isEqualTo(player);
        assertThat(req.getValue().authorizer()).isNull();
        assertThat(req.getValue().message()).isEqualTo("Business deposit");
    }

    @Test
    void depositToAccount_unresolvableTreasuryAccount_isNotTreatedAsArchived() {
        // Pins current behaviour: a null Treasury account row is not an "archived"
        // refusal; the deposit proceeds and Treasury's transfer is the arbiter.
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(null);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(true);
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(6L);

        assertThat(svc.depositToAccount(1, 99, player, BigDecimal.ONE)).isEqualTo(6L);
    }

    @Test
    void payIntoAccount_unresolvableTreasuryAccount_isNotTreatedAsArchived() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(null);
        when(treasury.resolveOrCreatePersonal(player)).thenReturn(personal(7));
        when(treasury.hasFunds(7, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(67L);

        assertThat(svc.payIntoAccount(1, 99, player, BigDecimal.ONE)).isEqualTo(67L);
    }

    // ---------- payOut: amount validation + authorization ----------

    @ParameterizedTest
    @ValueSource(strings = {"0.001", "10.005", "1e999999999", "0", "-5"})
    void everyOutboundPayment_rejectsInvalidAmounts_beforeAnyLedgerCall(String raw) {
        BigDecimal amount = new BigDecimal(raw);
        lenient().when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        lenient().when(firms.getFirmById(2)).thenReturn(firm(2, 200));
        lenient().when(treasury.resolveOrCreatePersonal(target)).thenReturn(personal(7));
        List<ThrowingCallable> payments = List.of(
                () -> svc.payPlayer(1, target, player, amount),
                () -> svc.payPlayerFromAccount(1, 99, target, player, amount),
                () -> svc.payAccount(1, 99, account(200, false, false), player, amount, null),
                () -> svc.payFirm(1, 2, player, amount),
                () -> svc.payFirmFromAccount(1, 99, 2, player, amount),
                () -> svc.payIntoAccount(1, 99, player, amount));
        for (ThrowingCallable payment : payments) {
            assertKeyed(payment, BadCommandException.class, "business.finance.invalid-amount");
        }
        verify(treasury, never()).getAccountById(anyInt());
        verify(treasury, never()).canAccessAccount(any(), anyInt());
        verify(treasury, never()).hasFunds(anyInt(), any());
        verify(treasury, never()).transfer(any());
    }

    @Test
    void payPlayer_authorizationRequired_memberWhoIsNotAnAuthorizer_isRefused_andNoMoneyMoves() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(personal(7));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, true));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.TEN)).thenReturn(true);
        when(treasury.getAuthorizers(100)).thenReturn(authorizers(100, otherAuthorizer));

        assertKeyed(
                () -> svc.payPlayer(1, target, player, BigDecimal.TEN),
                NoPermissionException.class,
                "business.finance.not-authorizer");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void payPlayerFromAccount_authorizationRequired_memberWhoIsNotAnAuthorizer_isRefused() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(personal(7));
        when(treasury.getAccountById(99)).thenReturn(account(99, false, true));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, BigDecimal.ONE)).thenReturn(true);
        when(treasury.getAuthorizers(99)).thenReturn(authorizers(99, otherAuthorizer));

        assertKeyed(
                () -> svc.payPlayerFromAccount(1, 99, target, player, BigDecimal.ONE),
                NoPermissionException.class,
                "business.finance.not-authorizer");
        verify(treasury, never()).transfer(any());
    }

    @Test
    void payFirmFromAccount_authorizationRequired_authorizerAmongSeveral_isRecordedAsAuthorizer() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        when(firms.getFirmById(2)).thenReturn(firm(2, 200));
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        when(treasury.getAccountById(99)).thenReturn(account(99, false, true));
        when(treasury.canAccessAccount(player, 99)).thenReturn(true);
        when(treasury.hasFunds(99, new BigDecimal("40.00"))).thenReturn(true);
        when(treasury.getAuthorizers(99)).thenReturn(authorizers(99, otherAuthorizer, player));
        when(treasury.transfer(any())).thenReturn(82L);

        assertThat(svc.payFirmFromAccount(1, 99, 2, player, new BigDecimal("40.00")))
                .isEqualTo(82L);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury).transfer(req.capture());
        assertThat(req.getValue().fromAccountId()).isEqualTo(99);
        assertThat(req.getValue().toAccountId()).isEqualTo(200);
        assertThat(req.getValue().amount()).isEqualByComparingTo("40.00");
        assertThat(req.getValue().initiator()).isEqualTo(player);
        assertThat(req.getValue().authorizer()).isEqualTo(player);
    }

    @Test
    @SuppressWarnings("unchecked") // varargs thenReturn of Optional<FirmPlayer>
    void payPlayer_reasonNamesTheFirmAndTheRecipient_fallingBackToUuid() {
        when(firms.getFirmById(1)).thenReturn(namedFirm(1, 100, "Acme"));
        when(treasury.resolveOrCreatePersonal(target)).thenReturn(personal(7));
        when(treasury.getAccountById(100)).thenReturn(account(100, false, false));
        when(treasury.canAccessAccount(player, 100)).thenReturn(true);
        when(treasury.hasFunds(100, BigDecimal.ONE)).thenReturn(true);
        when(treasury.transfer(any())).thenReturn(1L, 2L);

        io.paradaux.business.internal.model.FirmPlayer steve = new io.paradaux.business.internal.model.FirmPlayer();
        steve.setCurrentName("Steve");
        when(players.findByUuid(target)).thenReturn(java.util.Optional.of(steve), java.util.Optional.empty());

        svc.payPlayer(1, target, player, BigDecimal.ONE);
        svc.payPlayer(1, target, player, BigDecimal.ONE);

        ArgumentCaptor<TransferRequest> req = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury, org.mockito.Mockito.times(2)).transfer(req.capture());
        assertThat(req.getAllValues().get(0).message()).isEqualTo("Business payment: Acme -> Steve");
        assertThat(req.getAllValues().get(1).message()).isEqualTo("Business payment: Acme -> " + target);
    }

    // ---------- pagination clamps at the boundary ----------

    @Test
    void getTransactions_pageSizeOfOne_isHonoured() {
        when(firms.getFirmById(1)).thenReturn(firm(1, 100));
        Page<TransactionEntry> page = new Page<>(List.of(), 0, 0, 1);
        when(treasury.getTransactionHistory(100, 0, 1)).thenReturn(page);
        assertThat(svc.getTransactions(1, 1, 1)).isSameAs(page);
    }

    @Test
    void getAggregateTransactions_pageSizeOfOne_isHonoured() {
        when(firmAccounts.listAccountsByFirm(1)).thenReturn(List.of(new FirmAccount(1, 10, null)));
        Page<TransactionEntry> page = new Page<>(List.of(), 0, 0, 1);
        when(treasury.getTransactionHistory(List.of(10), 0, 1)).thenReturn(page);
        assertThat(svc.getAggregateTransactions(1, 1, 1)).isSameAs(page);
    }

    @Test
    void getAccountTransactions_clampsBelowOne_andHonoursPageSizeOfOne() {
        when(firmAccounts.isFirmAccount(1, 99)).thenReturn(true);
        Page<TransactionEntry> clamped = new Page<>(List.of(), 0, 0, 10);
        Page<TransactionEntry> single = new Page<>(List.of(), 0, 0, 1);
        when(treasury.getTransactionHistory(99, 0, 10)).thenReturn(clamped);
        when(treasury.getTransactionHistory(99, 0, 1)).thenReturn(single);
        assertThat(svc.getAccountTransactions(1, 99, 0, 0)).isSameAs(clamped);
        assertThat(svc.getAccountTransactions(1, 99, 1, 1)).isSameAs(single);
    }

    @Test
    void getFirmBalanceTop_pageSizeOfOne_returnsOnlyTheTopFirm() {
        when(firms.listAllActiveFirms()).thenReturn(List.of(namedFirm(1, 10, "A"), namedFirm(2, 20, "B")));
        when(firmAccounts.listActiveAccountLinks())
                .thenReturn(List.of(new FirmAccount(1, 10, null), new FirmAccount(2, 20, null)));
        when(treasury.getBalancesByIds(List.of(10, 20)))
                .thenReturn(Map.of(10, new BigDecimal("5"), 20, new BigDecimal("9")));

        Page<io.paradaux.business.model.FirmBalanceEntry> page = svc.getFirmBalanceTop(1, 1);
        assertThat(page.items()).extracting(e -> e.displayName()).containsExactly("B");
        assertThat(page.totalCount()).isEqualTo(2);
    }
}
