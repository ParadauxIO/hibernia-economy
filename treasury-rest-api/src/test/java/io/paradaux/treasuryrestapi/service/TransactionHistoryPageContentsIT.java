package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasuryrestapi.dto.TransactionItem;
import io.paradaux.treasuryrestapi.dto.TransactionsResponse;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Contents, order and counts of the paged account history. */
class TransactionHistoryPageContentsIT extends EmbeddedDbIT {

    @Autowired
    private TransactionService transactionService;

    private static final UUID OWNER = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID OTHER = UUID.fromString("66666666-6666-6666-6666-666666666666");

    /** Expected rows for account 1, newest first. */
    private final List<Expected> expected = new ArrayList<>();

    private record Expected(long txnId, String message, String amount, Long counterpartyAccountId) {}

    private VerifiedToken token() {
        return new VerifiedToken(1L, OWNER, "PERSONAL", 1L, null);
    }

    @BeforeEach
    void seed() {
        insertAccount(1, "PERSONAL", OWNER, "first");
        insertAccount(2, "PERSONAL", OTHER, "second");
        insertAccount(3, "PERSONAL", UUID.fromString("77777777-7777-7777-7777-777777777777"), "third");
        for (int i = 0; i < 23; i++) {
            String message = "entry-" + i;
            if (i % 5 == 0) {
                long txn = insertSettledTxn(1, "1.00", message, OWNER);
                expected.add(0, new Expected(txn, message, "1.00", null));
            } else if (i % 3 == 0) {
                // A transfer between the other two accounts adds postings that are not on account 1.
                insertSettledTransfer(2, 3, "4.00", "unrelated-" + i, OTHER);
            } else if (i % 2 == 0) {
                long txn = insertSettledTransfer(1, 2, "2.00", message, OWNER);
                expected.add(0, new Expected(txn, message, "-2.00", 2L));
            } else {
                long txn = insertSettledTransfer(3, 1, "3.00", message, OTHER);
                expected.add(0, new Expected(txn, message, "3.00", 3L));
            }
        }
    }

    @Test
    void pages_returnEveryRowOnceNewestFirstWithCounterparty() {
        int limit = 4;
        int pages = (int) Math.ceil(expected.size() / (double) limit);
        List<TransactionItem> seen = new ArrayList<>();
        for (int page = 1; page <= pages + 1; page++) {
            TransactionsResponse resp = transactionService.getTransactions(token(), 1, page, limit);
            assertThat(resp.page()).isEqualTo(page);
            assertThat(resp.totalItems()).isEqualTo(expected.size());
            assertThat(resp.totalPages()).isEqualTo(pages);
            int from = Math.min((page - 1) * limit, expected.size());
            int to = Math.min(from + limit, expected.size());
            assertThat(resp.items()).hasSize(to - from);
            seen.addAll(resp.items());
        }

        assertThat(seen).hasSize(expected.size());
        for (int i = 0; i < expected.size(); i++) {
            Expected e = expected.get(i);
            TransactionItem item = seen.get(i);
            assertThat(item.txnId()).as("row %d", i).isEqualTo(e.txnId());
            assertThat(item.message()).isEqualTo(e.message());
            assertThat(new java.math.BigDecimal(item.amount())).isEqualByComparingTo(e.amount());
            assertThat(item.memo()).isEqualTo(e.message());
            assertThat(item.settledAt()).isNotNull();
            assertThat(item.pluginSystem()).isEqualTo("test");
            assertThat(item.initiatorUuid()).isNotNull();
            if (e.counterpartyAccountId() == null) {
                assertThat(item.counterparty()).isNull();
            } else {
                assertThat(item.counterparty()).isNotNull();
                assertThat(item.counterparty().accountId()).isEqualTo(e.counterpartyAccountId());
            }
        }
        for (int i = 1; i < seen.size(); i++) {
            assertThat(seen.get(i).postingId()).isLessThan(seen.get(i - 1).postingId());
        }
    }

    @Test
    void pageBeyondTheLastRow_isEmptyWithUnchangedTotals() {
        TransactionsResponse resp = transactionService.getTransactions(token(), 1, 50, 10);
        assertThat(resp.items()).isEmpty();
        assertThat(resp.totalItems()).isEqualTo(expected.size());
    }
}
