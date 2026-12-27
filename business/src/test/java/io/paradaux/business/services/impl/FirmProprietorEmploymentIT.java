package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.paradaux.business.chat.FirmChatService;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmEmployee;
import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmAreaShopService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmRequestService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.testsupport.IntegrationTestBase;
import io.paradaux.business.threading.MainThreadAccess;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.internal.api.TreasuryApiImpl;
import io.paradaux.treasury.model.economy.AccountMember;
import io.paradaux.treasury.testsupport.TestServicesModule;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.guice.MyBatisModule;

/**
 * Proprietor employment rules (ADT-240) against a real database and the real
 * Treasury: completing a consented transfer ends the previous proprietor's
 * employment, and a firm's proprietor cannot be offered or given employment.
 */
class FirmProprietorEmploymentIT extends IntegrationTestBase {

    private TreasuryApi treasury;
    private FirmServiceImpl firms;
    private FirmRequestService requestService;
    private FirmStaffService staffService;
    private FirmStaffMapper staffMapper;
    private FirmRequestMapper requestMapper;

    @BeforeEach
    void wire() {
        Injector treasuryInjector = Guice.createInjector(
                new io.paradaux.treasury.guice.DatabaseModule(dataSource), new TestServicesModule());
        treasuryInjector
                .getInstance(io.paradaux.treasury.services.LedgerService.class)
                .bootstrapGovernmentAccounts();
        treasury = treasuryInjector.getInstance(TreasuryApiImpl.class);

        Injector business = Guice.createInjector(
                new MyBatisModule() {
                    @Override
                    protected void initialize() {
                        environmentId("proprietor-employment-test");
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
        staffService = business.getInstance(FirmStaffService.class);
        staffMapper = mapper(FirmStaffMapper.class);
        requestMapper = mapper(FirmRequestMapper.class);
    }

    private void addRole(int firmId, String name, int rank, RolePermission permission) {
        FirmRoleMapper roleMapper = mapper(FirmRoleMapper.class);
        roleMapper.insertRole(new FirmRole(firmId, name, rank));
        roleMapper.addRolePermission(new FirmRolePermission(firmId, name, permission));
    }

    private List<UUID> currentEmployees(int firmId) {
        return staffMapper.listCurrentEmployeesByFirm(firmId).stream()
                .map(FirmEmployee::getPlayerUuid)
                .map(UUID::fromString)
                .toList();
    }

    @Test
    void completeTransferProprietorship_endsPreviousProprietorEmployment_keepsOtherStaff() {
        UUID seller = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        UUID clerk = UUID.randomUUID();
        Firm firm = firms.createFirm("Handoverco", seller);
        int firmId = firm.getFirmId();
        // The default "Proprietor" role carries ADMIN.
        addRole(firmId, "Clerk", 50, RolePermission.FINANCIAL);
        // Employment rows that predate the transfer, written through the mapper.
        staffMapper.insertEmployment(firmId, seller.toString(), "Proprietor", seller.toString());
        staffMapper.insertEmployment(firmId, buyer.toString(), "Clerk", seller.toString());
        staffMapper.insertEmployment(firmId, clerk.toString(), "Clerk", seller.toString());
        requestMapper.createTransferRequest(
                firmId, buyer.toString(), "tok", LocalDateTime.now().plusMinutes(10));
        requestMapper.confirmTransfer(firmId, buyer.toString(), "tok");

        UUID previous = requestService
                .completeTransferProprietorship("Handoverco", buyer)
                .previousProprietor();

        sqlSession.clearCache();
        assertThat(previous).isEqualTo(seller);
        assertThat(mapper(FirmMapper.class).getFirmById(firmId).getProprietorUuid())
                .isEqualToIgnoringCase(buyer.toString());
        assertThat(currentEmployees(firmId)).doesNotContain(seller, buyer).contains(clerk);
        assertThat(staffMapper.getCurrentRole(firmId, clerk.toString())).isEqualTo("Clerk");
        assertThat(staffService.hasPermission(firmId, seller, RolePermission.ADMIN))
                .isFalse();
        assertThat(staffService.hasPermission(firmId, buyer, RolePermission.ADMIN))
                .isTrue();
        int accountId = firm.getDefaultAccountId();
        assertThat(treasury.canAccessAccount(seller, accountId)).isFalse();
        assertThat(treasury.getAuthorizers(accountId))
                .extracting(AccountMember::getMemberUuid)
                .doesNotContain(seller);
        assertThat(treasury.canAccessAccount(buyer, accountId)).isTrue();
        assertThat(treasury.getAuthorizers(accountId))
                .extracting(AccountMember::getMemberUuid)
                .contains(buyer);
    }

    @Test
    void offerEmployment_toProprietor_isRefused() {
        UUID owner = UUID.randomUUID();
        UUID manager = UUID.randomUUID();
        Firm firm = firms.createFirm("Ownerco", owner);
        addRole(firm.getFirmId(), "Deputy", 10, RolePermission.ADMIN);
        staffMapper.insertEmployment(firm.getFirmId(), manager.toString(), "Deputy", owner.toString());

        assertThatThrownBy(() -> requestService.offerEmployment(firm.getFirmId(), owner, manager))
                .isInstanceOf(BadCommandException.class)
                .hasMessageContaining("proprietor");
        assertThat(requestMapper.hasPendingJobOffer(firm.getFirmId(), owner.toString()))
                .isFalse();
    }

    @Test
    void offerEmployment_byTheProprietorToThemselves_keepsTheSelfMessage() {
        UUID owner = UUID.randomUUID();
        Firm firm = firms.createFirm("Selfco", owner);

        assertThatThrownBy(() -> requestService.offerEmployment(firm.getFirmId(), owner, owner))
                .isInstanceOf(BadCommandException.class)
                .hasMessageContaining("yourself");
    }

    @Test
    void hireEmployee_proprietor_isRefusedAndNoRowIsWritten() {
        UUID owner = UUID.randomUUID();
        UUID manager = UUID.randomUUID();
        Firm firm = firms.createFirm("Hireco", owner);
        int firmId = firm.getFirmId();
        addRole(firmId, "Deputy", 10, RolePermission.ADMIN);
        staffMapper.insertEmployment(firmId, manager.toString(), "Deputy", owner.toString());

        assertThatThrownBy(() -> staffService.hireEmployee(firmId, owner, manager))
                .isInstanceOf(BadCommandException.class)
                .hasMessageContaining("proprietor");
        assertThatThrownBy(() -> staffService.hireEmployeeFromInvite(firmId, owner, manager))
                .isInstanceOf(BadCommandException.class)
                .hasMessageContaining("proprietor");
        assertThat(staffMapper.isEmployedBy(firmId, owner.toString())).isFalse();

        // Ordinary hiring still works.
        UUID other = UUID.randomUUID();
        staffService.hireEmployee(firmId, other, manager);
        assertThat(staffMapper.isEmployedBy(firmId, other.toString())).isTrue();
    }
}
