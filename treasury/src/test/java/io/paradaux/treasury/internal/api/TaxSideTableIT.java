package io.paradaux.treasury.internal.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.util.Modules;
import io.paradaux.common.BalanceTaxBrackets;
import io.paradaux.treasury.api.TaxApi;
import io.paradaux.treasury.guice.DatabaseModule;
import io.paradaux.treasury.internal.model.config.SourceIncomeTaxConfiguration;
import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.tax.TaxCollection;
import io.paradaux.treasury.model.tax.TaxResult;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.testsupport.TestFeatureFlags;
import io.paradaux.treasury.testsupport.TestServicesModule;
import io.paradaux.treasury.utils.Idempotency;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The tax side table (ADT-248): with {@code treasury.tax_side_table} on, every {@link TaxApi}
 * collection path writes exactly one {@code ledger_txn_tax} row whose kind equals the
 * {@code ledger_txns.tax_kind} virtual value for the same txn; with it off, nothing is written.
 *
 * <p>The collections mirror the four production writers: the personal balance tax, the Business
 * firm balance tax (both tagged with their bracket), ChestShop sales tax, and source income tax.
 */
class TaxSideTableIT extends IntegrationTestBase {

    private static final BalanceTaxBrackets.Bracket BRACKET =
            new BalanceTaxBrackets.Bracket(new BigDecimal("1000.00"), null, new BigDecimal("0.0100"));

    private TaxApi taxApi;
    private TestFeatureFlags flags;
    private int payer;

    @BeforeEach
    void setUp() {
        this.injector = Guice.createInjector(
                new DatabaseModule(this.dataSource),
                Modules.override(new TestServicesModule()).with(new EnabledSourceIncomeTaxModule()));
        LedgerService ledger = injector.getInstance(LedgerService.class);
        AccountService accounts = injector.getInstance(AccountService.class);
        taxApi = injector.getInstance(TaxApi.class);
        flags = injector.getInstance(TestFeatureFlags.class);
        ledger.bootstrapGovernmentAccounts();
        UUID player = UUID.randomUUID();
        ledger.resolveOrCreatePersonal(player);
        Account account = accounts.getAccountByUUID(player);
        payer = account.getAccountId();
        payerUuid = player;
    }

    private UUID payerUuid;

    private TaxCollection personal(String key) {
        return TaxCollection.toDefaultAccount(
                        payer,
                        new BigDecimal("12.34"),
                        "personal-balance-tax",
                        "Personal balance tax (1d @ 1%/wk)" + BRACKET.ledgerTag(),
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        "treasury",
                        Idempotency.sha256(key))
                .withBracketKey(BRACKET.key());
    }

    private TaxCollection corporate(String key) {
        return TaxCollection.toDefaultAccount(
                        payer,
                        new BigDecimal("5.00"),
                        "balance_tax",
                        "Weekly Corporate Balance Tax" + BRACKET.ledgerTag(),
                        new UUID(0L, 0L),
                        "business",
                        Idempotency.sha256(key))
                .withBracketKey(BRACKET.key());
    }

    private TaxCollection sales(String key) {
        return TaxCollection.toDefaultAccount(
                payer,
                new BigDecimal("2.50"),
                "chestshop-sales-tax",
                "ChestShop sales tax (5% of 50.00) — sold 1 DIAMOND",
                UUID.randomUUID(),
                "ChestShop",
                Idempotency.sha256(key));
    }

    private record Row(long txnId, String sideKind, String sideBracket, String virtualKind) {}

    /** One row per tax txn, joined to the virtual column, read in a single query. */
    private List<Row> taxRows() throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT t.txn_id, x.tax_kind, x.bracket_key, t.tax_kind "
                        + "FROM ledger_txns t LEFT JOIN ledger_txn_tax x ON x.txn_id = t.txn_id "
                        + "WHERE t.tax_kind IS NOT NULL OR x.txn_id IS NOT NULL ORDER BY t.txn_id")) {
            List<Row> rows = new java.util.ArrayList<>();
            while (rs.next()) rows.add(new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            return rows;
        }
    }

    private long sideRowCount() throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM ledger_txn_tax")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void flagOn_everyTaxApiPathWritesOneRowMatchingTheVirtualColumn() throws SQLException {
        flags.set(TaxApiImpl.RECORD_TAX_FLAG, true);

        assertThat(taxApi.collectTax(personal("a"))).isInstanceOf(TaxResult.Collected.class);
        assertThat(taxApi.collectBatch(List.of(corporate("b"), sales("c"))))
                .allSatisfy(r -> assertThat(r).isInstanceOf(TaxResult.Collected.class));
        assertThat(taxApi.collectRateTax(
                        payer,
                        new BigDecimal("100.00"),
                        new BigDecimal("0.05"),
                        "chestshop-sales-tax",
                        "ChestShop sales tax (5% of 100.00) — rate path",
                        UUID.randomUUID(),
                        "ChestShop",
                        Idempotency.sha256("d")))
                .isInstanceOf(TaxResult.Collected.class);
        int destination = taxApi.getDefaultTaxAccountId();
        assertThat(taxApi.collectRateTax(
                        payer,
                        destination,
                        new BigDecimal("100.00"),
                        new BigDecimal("0.05"),
                        "chestshop-sales-tax",
                        "ChestShop sales tax (5% of 100.00) — explicit destination",
                        UUID.randomUUID(),
                        "ChestShop",
                        Idempotency.sha256("e")))
                .isInstanceOf(TaxResult.Collected.class);
        assertThat(taxApi.applySourceIncomeTax(payerUuid, new BigDecimal("100.00"), "Realty"))
                .isInstanceOf(TaxResult.Collected.class);

        List<Row> rows = taxRows();
        assertThat(rows).hasSize(6);
        assertThat(rows).allSatisfy(r -> assertThat(r.sideKind()).isNotNull().isEqualTo(r.virtualKind()));
        assertThat(rows)
                .extracting(Row::sideKind)
                .containsExactly("personal", "corporate", "sales", "sales", "sales", "income");
        assertThat(rows)
                .extracting(Row::sideBracket)
                .containsExactly(BRACKET.key(), BRACKET.key(), null, null, null, null);
        assertThat(sideRowCount()).isEqualTo(6);
    }

    @Test
    void flagOn_aReplayedCollectionDoesNotWriteASecondRow() throws SQLException {
        flags.set(TaxApiImpl.RECORD_TAX_FLAG, true);

        taxApi.collectTax(personal("same"));
        taxApi.collectTax(personal("same"));

        assertThat(taxRows()).hasSize(1);
        assertThat(sideRowCount()).isEqualTo(1);
    }

    @Test
    void flagOn_aTaxTypeTheLedgerDoesNotClassifyWritesNoRow() throws SQLException {
        flags.set(TaxApiImpl.RECORD_TAX_FLAG, true);

        TaxResult result = taxApi.collectTax(TaxCollection.toDefaultAccount(
                payer,
                new BigDecimal("1.00"),
                "property-tax",
                "Weekly Property Tax: plot",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                "realty",
                null));

        assertThat(result).isInstanceOf(TaxResult.Collected.class);
        assertThat(sideRowCount()).isZero();
    }

    @Test
    void flagOff_nothingIsWritten() throws SQLException {
        taxApi.collectTax(personal("a"));
        taxApi.collectBatch(List.of(corporate("b"), sales("c")));
        taxApi.applySourceIncomeTax(payerUuid, new BigDecimal("100.00"), "Realty");

        assertThat(sideRowCount()).isZero();
        // The four collections are still classified by the existing virtual column.
        assertThat(taxRows()).hasSize(4).allSatisfy(r -> {
            assertThat(r.virtualKind()).isNotNull();
            assertThat(r.sideKind()).isNull();
        });
    }

    @Test
    void flagOn_aFailedSideRowInsertDoesNotFailOrRepeatTheCollection() throws SQLException {
        flags.set(TaxApiImpl.RECORD_TAX_FLAG, true);
        AccountService accounts = injector.getInstance(AccountService.class);
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE TRIGGER trg_adt248_refuse BEFORE INSERT ON ledger_txn_tax FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'refused'");
            try {
                TaxResult first = taxApi.collectTax(personal("fails"));
                TaxResult replay = taxApi.collectTax(personal("fails"));

                assertThat(first).isInstanceOf(TaxResult.Collected.class);
                assertThat(replay).isInstanceOf(TaxResult.Collected.class);
                assertThat(((TaxResult.Collected) replay).txnId()).isEqualTo(((TaxResult.Collected) first).txnId());
            } finally {
                s.execute("DROP TRIGGER IF EXISTS trg_adt248_refuse");
            }
        }

        assertThat(sideRowCount()).isZero();
        assertThat(taxRows()).hasSize(1);
        assertThat(accounts.getBalanceByOwnerUuid(payerUuid)).isEqualByComparingTo("9987.66");
    }

    @Test
    void flagOn_aBracketKeyOverTheColumnWidthIsStoredAsNull() throws SQLException {
        flags.set(TaxApiImpl.RECORD_TAX_FLAG, true);

        TaxResult result = taxApi.collectTax(personal("long").withBracketKey("9".repeat(256)));
        TaxResult exact = taxApi.collectTax(personal("exact").withBracketKey("9".repeat(255)));

        assertThat(result).isInstanceOf(TaxResult.Collected.class);
        assertThat(exact).isInstanceOf(TaxResult.Collected.class);
        assertThat(taxRows()).extracting(Row::sideKind).containsExactly("personal", "personal");
        assertThat(taxRows()).extracting(Row::sideBracket).containsExactly(null, "9".repeat(255));
    }

    @Test
    void flagOn_thePluginSystemIsMatchedWithoutRegardToCase() throws SQLException {
        flags.set(TaxApiImpl.RECORD_TAX_FLAG, true);

        taxApi.collectTax(sales("case").withBracketKey(null));
        taxApi.collectTax(TaxCollection.toDefaultAccount(
                payer,
                new BigDecimal("1.00"),
                "chestshop-sales-tax",
                "ChestShop sales tax (5% of 20.00) — case",
                UUID.randomUUID(),
                "chestshop",
                Idempotency.sha256("lower")));

        assertThat(taxRows()).allSatisfy(r -> assertThat(r.sideKind()).isEqualTo(r.virtualKind()));
        assertThat(sideRowCount()).isEqualTo(taxRows().size());
    }

    /** Provides an enabled SourceIncomeTaxConfiguration with one explicit plugin rate. */
    static class EnabledSourceIncomeTaxModule extends AbstractModule {
        @Provides
        @Singleton
        SourceIncomeTaxConfiguration enabled() {
            return SourceIncomeTaxConfiguration.forTesting(
                    true, new BigDecimal("0.05"), "DCGovernment", Map.of("Realty", new BigDecimal("0.10")));
        }
    }
}
