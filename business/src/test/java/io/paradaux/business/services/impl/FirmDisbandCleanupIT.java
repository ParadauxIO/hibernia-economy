package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.paradaux.business.chat.FirmChatService;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.internal.model.directdebit.DirectDebitKind;
import io.paradaux.business.internal.model.directdebit.DirectDebitMandate;
import io.paradaux.business.internal.model.directdebit.DirectDebitPeriod;
import io.paradaux.business.internal.model.directdebit.DirectDebitStatus;
import io.paradaux.business.mappers.DirectDebitMapper;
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
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.guice.MyBatisModule;

/**
 * Disbanding a firm ends what hangs off it (ADT-302), against a real database:
 * current employment, pending invites, in-flight ownership transfers and open
 * direct-debit mandates, without touching another firm.
 */
class FirmDisbandCleanupIT extends IntegrationTestBase {

    private FirmServiceImpl firms;
    private FirmRequestMapper requestMapper;
    private FirmStaffMapper staffMapper;
    private DirectDebitMapper mandateMapper;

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
                        environmentId("firm-disband-cleanup-test");
                        bindTransactionFactoryType(JdbcTransactionFactory.class);
                        addMapperClass(FirmMapper.class);
                        addMapperClass(FirmStaffMapper.class);
                        addMapperClass(FirmAccountsMapper.class);
                        addMapperClass(FirmRoleMapper.class);
                        addMapperClass(FirmRequestMapper.class);
                        addMapperClass(DirectDebitMapper.class);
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
        requestMapper = mapper(FirmRequestMapper.class);
        staffMapper = mapper(FirmStaffMapper.class);
        mandateMapper = mapper(DirectDebitMapper.class);
    }

    private long openMandate(Firm firm, UUID payer) {
        DirectDebitMandate m = new DirectDebitMandate();
        m.setFirmId(firm.getFirmId());
        m.setPayeeAccountId(firm.getDefaultAccountId());
        m.setPayerAccountId(firm.getDefaultAccountId());
        m.setPayerUuid(payer.toString());
        m.setKind(DirectDebitKind.ON_DEMAND);
        m.setPeriod(DirectDebitPeriod.DAILY);
        m.setCap(new BigDecimal("10.00"));
        m.setReference("test");
        m.setProposedByUuid(payer.toString());
        m.setProposedAt(LocalDateTime.now(ZoneOffset.UTC));
        m.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusDays(1));
        mandateMapper.insertMandate(m);
        return m.getMandateId();
    }

    @Test
    void disbandFirm_endsEmploymentInvitesTransfersAndMandates_forThatFirmOnly() {
        UUID owner = UUID.randomUUID();
        UUID clerk = UUID.randomUUID();
        UUID invitee = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        UUID payer = UUID.randomUUID();
        Firm firm = firms.createFirm("Closingco", owner);
        Firm other = firms.createFirm("Stayingco", UUID.randomUUID());
        int id = firm.getFirmId();
        staffMapper.insertEmployment(id, clerk.toString(), "Proprietor", owner.toString());
        staffMapper.insertEmployment(other.getFirmId(), clerk.toString(), "Proprietor", owner.toString());
        requestMapper.createInvite(
                id, invitee.toString(), owner.toString(), LocalDateTime.now().plusHours(1));
        requestMapper.createTransferRequest(
                id, buyer.toString(), "tok", LocalDateTime.now().plusMinutes(10));
        long mandate = openMandate(firm, payer);
        long otherMandate = openMandate(other, payer);

        firms.disbandFirm(id, owner);

        sqlSession.clearCache();
        assertThat(staffMapper.listCurrentEmployeesByFirm(id)).isEmpty();
        assertThat(staffMapper.listCurrentEmployeesByFirm(other.getFirmId())).hasSize(1);
        assertThat(requestMapper.hasPendingJobOffer(id, invitee.toString())).isFalse();
        assertThat(requestMapper.acceptTransfer(id, buyer.toString())).isZero();
        assertThat(mandateMapper.findMandate(mandate).getStatus()).isEqualTo(DirectDebitStatus.CANCELLED);
        assertThat(mandateMapper.findMandate(otherMandate).getStatus()).isEqualTo(DirectDebitStatus.PENDING);
    }

    @Test
    void insertEmployment_intoADisbandedFirm_writesNoRow() {
        UUID owner = UUID.randomUUID();
        UUID late = UUID.randomUUID();
        Firm firm = firms.createFirm("Lateco", owner);
        int id = firm.getFirmId();
        assertThat(staffMapper.insertEmployment(id, UUID.randomUUID().toString(), "Proprietor", owner.toString()))
                .isEqualTo(1);

        firms.disbandFirm(id, owner);

        assertThat(staffMapper.insertEmployment(id, late.toString(), "Proprietor", owner.toString()))
                .isZero();
        sqlSession.clearCache();
        assertThat(staffMapper.listCurrentEmployeesByFirm(id)).isEmpty();
    }
}
