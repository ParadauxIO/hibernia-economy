package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasuryrestapi.dto.TransferRequest;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * ADT-246: a transfer that is waiting for the balance locks of an account must re-check
 * that the account is still live once it holds them, because the account can be
 * archived by a transaction that commits in the meantime.
 */
class TransferArchiveRaceIT extends EmbeddedDbIT {

    @Autowired
    private TransferService transferService;

    private static final UUID OWNER = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

    @Test
    void transfer_toAccountArchivedWhileWaitingForLocks_isRefused() throws Exception {
        insertAccount(1, "PERSONAL", OWNER, "Src");
        insertAccount(2, "BUSINESS", null, "Firm");
        seedBalance(1, "100.00");
        seedBalance(2, "0.00");
        VerifiedToken token = new VerifiedToken(1L, OWNER, "PERSONAL", 1L, null);

        try (Connection archiver = dataSource.getConnection()) {
            archiver.setAutoCommit(false);
            try (Statement st = archiver.createStatement()) {
                st.executeQuery("SELECT balance FROM account_balances_mat WHERE account_id = 2 FOR UPDATE")
                        .close();
                st.executeUpdate("UPDATE accounts SET is_archived = 1 WHERE account_id = 2");
            }

            CompletableFuture<Object> transfer = CompletableFuture.supplyAsync(() -> {
                try {
                    return transferService.transfer(token, new TransferRequest(null, 2L, "10.00", "pay"), null);
                } catch (ApiException e) {
                    return e;
                }
            });

            awaitLockWait();
            archiver.commit();

            Object outcome = get(transfer);
            assertThat(outcome).isInstanceOf(ApiException.class);
            assertThat(((ApiException) outcome).getErrorCode()).isEqualTo("ACCOUNT_NOT_FOUND");
        }
        assertThat(sumPostings(2)).isEqualByComparingTo("0.00");
        assertThat(matBalance(2)).isEqualByComparingTo("0.00");
        assertThat(matBalance(1)).isEqualByComparingTo("100.00");
    }

    private void awaitLockWait() throws SQLException, InterruptedException {
        for (int i = 0; i < 100; i++) {
            try (Connection c = dataSource.getConnection();
                    Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT COUNT(*) FROM information_schema.INNODB_TRX WHERE trx_state = 'LOCK WAIT'")) {
                rs.next();
                if (rs.getInt(1) > 0) return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("transfer never waited for the balance lock");
    }

    private static Object get(CompletableFuture<Object> future) throws Exception {
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError(e.getCause());
        }
    }
}
