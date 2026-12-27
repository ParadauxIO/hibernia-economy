package io.paradaux.business.testsupport;

import static org.mockito.Mockito.mock;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.paradaux.business.chat.FirmChatService;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmAreaShopService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.services.impl.FirmServiceImpl;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.internal.api.TreasuryApiImpl;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.PlayerDirectoryService;
import io.paradaux.treasury.testsupport.TestFeatureFlags;
import io.paradaux.treasury.testsupport.TestServicesModule;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.mybatis.guice.MyBatisModule;

/**
 * PAR-501 fixture: Business over the REAL Treasury on one database, with one switchable flag
 * object that both sides read, so a test can run each path with the flags off, recording only
 * and enforcing. The flags are set in the database too, because the refusal is a trigger.
 *
 * <p>{@code firmMapper} is a delegating mock of the real mapper so a test can stub one call
 * (to simulate a race or a failure) and still run every other query against the database.
 */
public abstract class NameNamespaceTestBase extends IntegrationTestBase {

    protected TestFeatureFlags flags;
    protected TreasuryApi treasury;
    protected AccountService treasuryAccounts;
    protected PlayerDirectoryService directory;
    protected FirmServiceImpl firms;
    protected FirmMapper firmMapper;
    protected FirmMapper realFirmMapper;
    protected FirmAccountsMapper firmAccountsMapper;
    protected final FirmConfiguration firmConfig = mock(FirmConfiguration.class);

    @BeforeEach
    void wireNameNamespace() {
        Injector treasuryInjector = Guice.createInjector(
                new io.paradaux.treasury.guice.DatabaseModule(dataSource), new TestServicesModule());
        treasuryInjector.getInstance(LedgerService.class).bootstrapGovernmentAccounts();
        flags = treasuryInjector.getInstance(TestFeatureFlags.class);
        treasuryAccounts = treasuryInjector.getInstance(AccountService.class);
        directory = treasuryInjector.getInstance(PlayerDirectoryService.class);
        treasury = Mockito.spy(treasuryInjector.getInstance(TreasuryApiImpl.class));

        Injector business = Guice.createInjector(
                new MyBatisModule() {
                    @Override
                    protected void initialize() {
                        environmentId("name-namespace-test");
                        bindTransactionFactoryType(JdbcTransactionFactory.class);
                        addMapperClass(FirmMapper.class);
                        addMapperClass(io.paradaux.business.mappers.FirmStaffMapper.class);
                        addMapperClass(FirmAccountsMapper.class);
                        addMapperClass(FirmRoleMapper.class);
                        addMapperClass(FirmRequestMapper.class);
                        addMapperClass(io.paradaux.business.mappers.DirectDebitMapper.class);
                    }
                },
                new AbstractModule() {
                    @Override
                    protected void configure() {
                        bind(DataSource.class).toInstance(dataSource);
                        bind(TreasuryApi.class).toInstance(treasury);
                        bind(FeatureFlagApi.class).toInstance(flags);
                        bind(FirmService.class).to(FirmServiceImpl.class);
                        bind(io.paradaux.business.threading.BusinessMessages.class)
                                .toInstance(org.mockito.Mockito.mock(
                                        io.paradaux.business.threading.BusinessMessages.class));
                        bind(FirmConfiguration.class).toInstance(firmConfig);
                        bind(FirmStaffService.class).toInstance(mock(FirmStaffService.class));
                        bind(FirmAccountService.class).toInstance(mock(FirmAccountService.class));
                        bind(FirmAreaShopService.class).toInstance(mock(FirmAreaShopService.class));
                        bind(FirmChatService.class).toInstance(mock(FirmChatService.class));
                        bind(FirmPlayerService.class).toInstance(mock(FirmPlayerService.class));
                    }
                });
        firms = business.getInstance(FirmServiceImpl.class);
        realFirmMapper = business.getInstance(FirmMapper.class);
        firmMapper = mock(FirmMapper.class, AdditionalAnswers.delegatesTo(realFirmMapper));
        firmAccountsMapper = business.getInstance(FirmAccountsMapper.class);
    }

    // ---- modes ----

    /** Both flags on, with the switch-on moment an hour back so events created now count. */
    protected void enforce() throws SQLException {
        flags.enforce(dataSource);
        switchedOn("1 HOUR");
    }

    protected void record() throws SQLException {
        flags.record(dataSource);
    }

    protected void off() throws SQLException {
        flags.off(dataSource);
    }

    /** Moves the moment enforcement was last switched on, e.g. {@code "40 DAY"} ago. */
    protected void switchedOn(String interval) throws SQLException {
        sql("UPDATE feature_flags SET updated_at = NOW() - INTERVAL " + interval + " WHERE name IN ('"
                + NameNamespaceFlags.NAME_CLAIMS + "', '" + NameNamespaceFlags.NAME_NAMESPACE + "')");
    }

    // ---- fixtures ----

    protected Firm firm(String name, UUID proprietor) {
        return firms.createFirm(name, proprietor);
    }

    /** A player logs in with this name. Never refused; logs DISPLACED if a firm holds the name. */
    protected UUID login(String name) {
        UUID player = UUID.randomUUID();
        directory.recordLogin(player, name, 1_000L);
        return player;
    }

    protected String firmName(int firmId) throws SQLException {
        return text("SELECT display_name FROM firm WHERE firm_id = " + firmId);
    }

    protected String accountLabel(int accountId) {
        return treasury.getAccountById(accountId).getDisplayName();
    }

    // ---- SQL ----

    protected void sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    protected long number(String query) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(query)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    protected String text(String query) throws SQLException {
        List<String> rows = strings(query);
        return rows.isEmpty() ? null : rows.get(0);
    }

    protected List<String> strings(String query) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(query)) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }
}
