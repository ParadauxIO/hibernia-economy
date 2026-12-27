package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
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
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmAreaShopService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmRequestService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.testsupport.IntegrationTestBase;
import io.paradaux.business.threading.MainThreadAccess;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.internal.api.TreasuryApiImpl;
import io.paradaux.treasury.testsupport.TestServicesModule;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.guice.MyBatisModule;

/**
 * A firm's BUSINESS API keys follow its ownership (ADT-234), against a real
 * database: both in-game proprietor changes and a disband revoke the firm's keys
 * in the same transaction, and never touch another firm's keys.
 */
class FirmApiKeyRevocationIT extends IntegrationTestBase {

    private FirmServiceImpl firms;
    private FirmRequestService requestService;
    private FirmRequestMapper requestMapper;

    @BeforeEach
    void wire() {
        Injector treasuryInjector = Guice.createInjector(
                new io.paradaux.treasury.guice.DatabaseModule(dataSource), new TestServicesModule());
        treasuryInjector
                .getInstance(io.paradaux.treasury.services.LedgerService.class)
                .bootstrapGovernmentAccounts();
        TreasuryApi treasury = treasuryInjector.getInstance(TreasuryApiImpl.class);

        Injector business = Guice.createInjector(
                new MyBatisModule() {
                    @Override
                    protected void initialize() {
                        environmentId("firm-api-key-revocation-test");
                        bindTransactionFactoryType(JdbcTransactionFactory.class);
                        addMapperClass(FirmMapper.class);
                        addMapperClass(FirmStaffMapper.class);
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
                        bind(FeatureFlagApi.class).toInstance(FeatureFlagApi.DISABLED);
                        bind(FirmService.class).to(FirmServiceImpl.class);
                        bind(io.paradaux.business.threading.BusinessMessages.class)
                                .toInstance(org.mockito.Mockito.mock(
                                        io.paradaux.business.threading.BusinessMessages.class));
                        bind(FirmConfiguration.class).toInstance(mock(FirmConfiguration.class));
                        bind(FirmStaffService.class).to(FirmStaffServiceImpl.class);
                        bind(FirmRequestService.class).to(FirmRequestServiceImpl.class);
                        bind(FirmAccountService.class).to(FirmAccountServiceImpl.class);
                        bind(FirmAreaShopService.class).toInstance(mock(FirmAreaShopService.class));
                        bind(FirmChatService.class).toInstance(mock(FirmChatService.class));
                        bind(FirmPlayerService.class).toInstance(mock(FirmPlayerService.class));
                        bind(MainThreadAccess.class).toInstance(mock(MainThreadAccess.class));
                    }
                });
        firms = (FirmServiceImpl) business.getInstance(FirmService.class);
        requestService = business.getInstance(FirmRequestService.class);
        requestMapper = mapper(FirmRequestMapper.class);
    }

    private static byte[] bin(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    private int insertKey(String type, int firmId, UUID owner) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO api_keys (key_type, firm_id, owner_uuid_bin, jwt_id, expires_at)"
                                + " VALUES (?, ?, ?, ?, DATE_ADD(NOW(), INTERVAL 30 DAY))",
                        java.sql.Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, type);
            ps.setInt(2, firmId);
            ps.setBytes(3, bin(owner));
            ps.setString(4, UUID.randomUUID().toString());
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private boolean revoked(int keyId) throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT revoked FROM api_keys WHERE key_id = ?")) {
            ps.setInt(1, keyId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    @Test
    void completeTransferProprietorship_revokesThePreviousProprietorsFirmKeys_only() throws Exception {
        UUID seller = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        Firm firm = firms.createFirm("Soldco", seller);
        Firm other = firms.createFirm("Neighbourco", otherOwner);
        int key = insertKey("BUSINESS", firm.getFirmId(), seller);
        int otherFirmKey = insertKey("BUSINESS", other.getFirmId(), otherOwner);
        requestMapper.createTransferRequest(
                firm.getFirmId(), buyer.toString(), "tok", LocalDateTime.now().plusMinutes(10));
        requestMapper.confirmTransfer(firm.getFirmId(), buyer.toString(), "tok");

        var completion = requestService.completeTransferProprietorship("Soldco", buyer);

        assertThat(completion.revokedKeys()).isEqualTo(1);
        assertThat(revoked(key)).isTrue();
        assertThat(revoked(otherFirmKey)).isFalse();
    }

    @Test
    void adminSetProprietor_revokesThePreviousProprietorsFirmKeys_only() throws Exception {
        UUID seller = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        Firm firm = firms.createFirm("Handedco", seller);
        Firm other = firms.createFirm("Elseco", otherOwner);
        int key = insertKey("BUSINESS", firm.getFirmId(), seller);
        int otherFirmKey = insertKey("BUSINESS", other.getFirmId(), otherOwner);

        firms.adminSetProprietor("Handedco", buyer, UUID.randomUUID());

        assertThat(revoked(key)).isTrue();
        assertThat(revoked(otherFirmKey)).isFalse();
    }

    @Test
    void disbandFirm_revokesTheFirmsKeys_only() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        Firm firm = firms.createFirm("Closedco", owner);
        Firm other = firms.createFirm("Openco", otherOwner);
        int key = insertKey("BUSINESS", firm.getFirmId(), owner);
        int otherFirmKey = insertKey("BUSINESS", other.getFirmId(), otherOwner);

        firms.disbandFirm(firm.getFirmId(), owner);

        assertThat(revoked(key)).isTrue();
        assertThat(revoked(otherFirmKey)).isFalse();
    }
}
