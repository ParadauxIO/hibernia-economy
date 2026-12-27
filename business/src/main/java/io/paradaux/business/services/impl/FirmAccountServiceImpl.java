package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.internal.model.FirmEmployee;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.business.model.*;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.utils.NameValidator;
import io.paradaux.common.NameReservationErrors;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountMember;
import io.paradaux.treasury.model.economy.AccountType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jetbrains.annotations.Nullable;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class FirmAccountServiceImpl implements FirmAccountService {

    private static final Logger LOG = Logger.getLogger(FirmAccountServiceImpl.class.getName());

    /** Linked accounts already reported as missing from Treasury, so the warning is logged once. */
    private final Set<Integer> reportedMissingAccounts = ConcurrentHashMap.newKeySet();

    /** Links checked per batch read in the recovery sweep; bounds each IN list. */
    static final int SWEEP_BATCH = 500;

    private final TreasuryApi treasury;
    private final FirmAccountsMapper firmAccounts;
    private final FirmMapper firms;
    private final FirmStaffMapper staff;
    private final FirmRoleMapper roles;
    private final FirmService firmService;

    /**
     * Per-firm locks serialising member/authorizer reconciliation. The sync is a
     * read-current → diff → mutate against Treasury with no DB transaction
     * spanning it, so two overlapping staff/role mutations on the same firm could
     * interleave and leave a qualifying employee removed (or a removed one
     * retained) — i.e. wrong access to firm money (ADT-12). Holding one lock per
     * firmId for the duration of a reconciliation makes the read-diff-mutate
     * atomic with respect to other reconciliations of the same firm in this JVM.
     * Treasury remains the access authority; this is neither a cross-plugin
     * transaction nor cross-process serialisation. Scheduled repair converges
     * partial writes against committed firm roles (ADT-91).
     */
    private final ConcurrentMap<Integer, ReentrantLock> firmSyncLocks = new ConcurrentHashMap<>();

    @Inject
    public FirmAccountServiceImpl(
            TreasuryApi treasury,
            FirmAccountsMapper firmAccounts,
            FirmMapper firms,
            FirmStaffMapper staff,
            FirmRoleMapper roles,
            FirmService firmService) {
        this.treasury = treasury;
        this.firmAccounts = firmAccounts;
        this.firms = firms;
        this.staff = staff;
        this.roles = roles;
        this.firmService = firmService;
    }

    @Override
    public Integer resolveShopAlias(String alias) {
        if (alias == null || !alias.matches("[A-Za-z]{1,12}")) return null;
        Integer accountId = firmAccounts.resolveShopAlias(alias);
        if (accountId == null) return null;
        Account account = treasury.getAccountById(accountId);
        return account == null || account.isArchived() ? null : accountId;
    }

    @Override
    public String getShopAlias(int firmId, int accountId) {
        return firmAccounts.getShopAlias(firmId, accountId);
    }

    @Transactional
    @Override
    public void setShopAlias(int firmId, int accountId, String alias, UUID actorId) {
        if (alias != null && !alias.matches("[A-Za-z]{1,12}")) {
            throw new BadCommandException("Shop aliases must be 1–12 alphabetic characters (A–Z) only.");
        }
        Firm firm = firms.getFirmById(firmId);
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
            throw new BadCommandException("Firm not found");
        }
        if (!firmService.isProprietor(firmId, actorId)
                && !roles.hasAction(firmId, actorId.toString(), RolePermission.ACCOUNT_ALIAS)) {
            throw new NoPermissionException("You need permission to manage shop aliases");
        }
        if (!firmAccounts.isFirmAccount(firmId, accountId)) {
            throw new BadCommandException("This account does not belong to the firm");
        }
        Account account = treasury.getAccountById(accountId);
        if (account == null || account.isArchived()) {
            throw new BadCommandException("Account not found or archived");
        }
        try {
            if (alias != null) {
                // Never let an old sign resolve to another account after an alias is reused.
                firmAccounts.reserveShopAlias(alias, accountId);
                if (!Integer.valueOf(accountId).equals(firmAccounts.getShopAliasReservation(alias))) {
                    throw new BadCommandException("That shop alias is already reserved by another account");
                }
            }
            if (firmAccounts.setShopAlias(firmId, accountId, alias) == 0) {
                throw new BadCommandException("Firm account is no longer active");
            }
        } catch (org.apache.ibatis.exceptions.PersistenceException e) {
            NameReservationErrors.userMessage(e).ifPresent(message -> {
                throw new BadCommandException(message);
            });
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 1062) {
                    throw new BadCommandException("That shop alias is already reserved by another account");
                }
            }
            throw e;
        }
    }

    @Transactional
    @Override
    public Account createAccount(Integer firmId, String accountName, UUID actorId) {
        if (!NameValidator.isValidAccountName(accountName)) {
            throw new BadCommandException(
                    "Account name must be 2–40 characters of letters, digits, space, underscore, hyphen, ampersand, or period.");
        }

        Firm firm = firms.getFirmById(firmId);
        // getFirmById is archived-inclusive; reject archived firms so a createAccount
        // racing a disband can't mint an orphan account against an archived firm.
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
            throw new BadCommandException("Firm not found");
        }

        if (!firmService.isProprietor(firmId, actorId)
                && !roles.hasAction(firmId, actorId.toString(), RolePermission.ACCOUNT_CREATE)) {
            throw new NoPermissionException("You need permission to create accounts");
        }

        // Serialise the duplicate-name check + create per firm so two concurrent
        // creates of the same name can't both pass the check and mint two accounts
        // (ADT-93). Reuses the per-firm reconciliation lock; it's reentrant, so the
        // syncAccountMembers call below (which re-acquires it) is safe.
        ReentrantLock lock = firmSyncLocks.computeIfAbsent(firmId, k -> new ReentrantLock());
        lock.lock();
        try {
            // Reject duplicate display names within the same firm. Without this,
            // a proprietor can spam-create N accounts named "Savings", each backed
            // by a distinct Treasury BUSINESS account_id — making subsequent
            // /business account deposit / withdraw by name ambiguous and the
            // member-sync churn unbounded. One batch read instead of N (ADT-36).
            List<Integer> existingIds = firmAccounts.listAccountsByFirm(firmId).stream()
                    .map(FirmAccount::getAccountId)
                    .toList();
            for (Account a : treasury.getAccountsByIds(existingIds).values()) {
                if (a.getDisplayName() != null && a.getDisplayName().equalsIgnoreCase(accountName)) {
                    throw new BadCommandException(
                            "An account named '" + accountName + "' already exists for this firm.");
                }
            }

            // Create Treasury account
            Account account;
            try {
                account = treasury.createAccount(
                        AccountType.BUSINESS, UUID.fromString(firm.getProprietorUuid()), accountName);
            } catch (RuntimeException e) {
                // Treasury has its own framework exception classes; render through Business's handler.
                NameReservationErrors.userMessage(e).ifPresent(message -> {
                    throw new BadCommandException(message);
                });
                throw e;
            }

            try {
                // Register it with the firm
                firmAccounts.insertFirmAccount(firmId, account.getAccountId());

                // Sync all current staff
                syncAccountMembers(firmId, account.getAccountId());
            } catch (RuntimeException ex) {
                compensateOrphanedAccount(account.getAccountId(), ex);
                throw ex;
            }

            return account;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Best-effort archive of a Treasury account left unlinked when the steps after its
     * creation fail. A failure to compensate is logged and attached to the original
     * cause rather than masking it.
     */
    private void compensateOrphanedAccount(int accountId, RuntimeException cause) {
        try {
            treasury.archiveAccount(accountId);
        } catch (RuntimeException cleanupFailure) {
            cause.addSuppressed(cleanupFailure);
            LOG.log(
                    Level.SEVERE,
                    "Failed to archive unlinked Treasury account " + accountId
                            + " after firm account creation failed; manual cleanup required.",
                    cleanupFailure);
        }
    }

    @Override
    public List<Account> listAccounts(Integer firmId) {
        // One batch read instead of one getAccountById per linked account (ADT-36).
        List<Integer> accountIds = firmAccounts.listAccountsByFirm(firmId).stream()
                .map(FirmAccount::getAccountId)
                .toList();
        Map<Integer, Account> byId = treasury.getAccountsByIds(accountIds);
        return accountIds.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    @Override
    public List<Integer> listAccountIds(Integer firmId) {
        return firmAccounts.listAccountsByFirm(firmId).stream()
                .map(FirmAccount::getAccountId)
                .toList();
    }

    @Transactional
    @Override
    public void setDefaultAccount(Integer firmId, Integer accountId, UUID actorId) {
        Firm firm = firms.getFirmById(firmId);
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
            throw new BadCommandException("Firm not found");
        }

        if (!firmService.isProprietor(firmId, actorId)
                && !roles.hasAction(firmId, actorId.toString(), RolePermission.ACCOUNT_DEFAULT)) {
            throw new NoPermissionException("You need permission to set the default account");
        }

        if (!firmAccounts.isFirmAccount(firmId, accountId)) {
            throw new BadCommandException("This account does not belong to the firm");
        }

        Firm update = new Firm();
        update.setFirmId(firmId);
        update.setDefaultAccountId(accountId);
        firms.updateFirm(update);
    }

    @Transactional
    @Override
    public void archiveAccount(Integer firmId, Integer accountId, UUID actorId) {
        Firm firm = firms.getFirmById(firmId);
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
            throw new BadCommandException("Firm not found");
        }

        if (!firmService.isProprietor(firmId, actorId)
                && !roles.hasAction(firmId, actorId.toString(), RolePermission.ACCOUNT_ARCHIVE)) {
            throw new NoPermissionException("You need permission to archive accounts");
        }

        if (!firmAccounts.isFirmAccount(firmId, accountId)) {
            throw new BadCommandException("This account does not belong to the firm");
        }

        if (firmAccounts.listAccountsByFirm(firmId).size() <= 1) {
            throw new BadCommandException("Cannot archive the firm's only account.");
        }

        Integer defaultAccountId = firm.getDefaultAccountId();
        if (defaultAccountId == null) {
            throw new BadCommandException(
                    "This firm has no default account to receive the balance. Set a default account first.");
        }

        if (defaultAccountId.equals(accountId)) {
            throw new BadCommandException("Cannot archive the default account. Set a different default account first.");
        }

        BigDecimal balance = treasury.getBalanceByAccountId(accountId);
        if (balance != null && balance.signum() < 0) {
            throw new BadCommandException(
                    "This account is overdrawn. Bring its balance back to zero before archiving.");
        }

        // Move the balance into the default account before archiving, so no money is
        // left stranded in an account the firm can no longer reach (PAR-582). sweepAll
        // reads the balance under its own row lock, so a credit landing after the
        // check above is still moved, and it is a no-op when the account is empty.
        treasury.sweepAll(accountId, defaultAccountId, "Account archived", actorId, "BusinessPlugin");
        treasury.archiveAccount(accountId);

        // Remove from firm_accounts
        firmAccounts.removeFirmAccount(firmId, accountId);
    }

    @Override
    public void syncAccountMembers(Integer firmId, Integer accountId) {
        // Serialise reconciliation per firm so concurrent staff/role mutations
        // can't interleave their read-diff-mutate against Treasury (ADT-12).
        ReentrantLock lock = firmSyncLocks.computeIfAbsent(firmId, k -> new ReentrantLock());
        lock.lock();
        try {
            reconcileAccountMembers(firmId, accountId);
        } finally {
            lock.unlock();
        }
    }

    private void reconcileAccountMembers(Integer firmId, Integer accountId) {
        Firm firm = firms.getFirmById(firmId);
        if (firm == null) {
            throw new BadCommandException("Firm not found");
        }

        if (!firmAccounts.isFirmAccount(firmId, accountId)) {
            throw new BadCommandException("This account does not belong to the firm");
        }
        reconcileAccountMembers(firm, accountId);
    }

    /** Reconciles one account the caller has already checked belongs to {@code firm}. */
    private void reconcileAccountMembers(Firm firm, int accountId) {
        UUID ownerUuid = UUID.fromString(firm.getProprietorUuid());
        List<FirmEmployee> employees = staff.listCurrentEmployeesByFirm(firm.getFirmId());
        // One read for every role, not one per role. Kept per call so later syncs see
        // role changes and revocations.
        Map<String, EnumSet<RolePermission>> permissionsByRole = employees.isEmpty()
                ? Map.of()
                : permissionsByFirmAndRole(roles.listFirmRolePermissionsByFirms(List.of(firm.getFirmId())))
                        .getOrDefault(firm.getFirmId(), Map.of());
        ExpectedAccess expected = expectedAccess(ownerUuid, employees, permissionsByRole);

        // Reconcile members: add missing, remove stale
        Set<UUID> currentMemberUuids = memberUuids(treasury.getMembers(accountId));
        for (UUID toAdd : expected.members()) {
            if (!currentMemberUuids.contains(toAdd)) {
                treasury.addMember(accountId, toAdd, ownerUuid);
            }
        }
        for (UUID toRemove : currentMemberUuids) {
            if (!expected.members().contains(toRemove)) {
                treasury.removeMember(accountId, toRemove);
            }
        }

        // Reconcile authorizers: add missing, remove stale
        Set<UUID> currentAuthorizerUuids = memberUuids(treasury.getAuthorizers(accountId));
        for (UUID toAdd : expected.authorizers()) {
            if (!currentAuthorizerUuids.contains(toAdd)) {
                treasury.addAuthorizer(accountId, toAdd, ownerUuid);
            }
        }
        for (UUID toRemove : currentAuthorizerUuids) {
            if (!expected.authorizers().contains(toRemove)) {
                treasury.removeAuthorizer(accountId, toRemove);
            }
        }
    }

    /** Who should hold access to every account of a firm. */
    record ExpectedAccess(Set<UUID> members, Set<UUID> authorizers) {}

    /**
     * The proprietor always has full access; staff whose role grants
     * {@code MONEY_AUTHORIZE} are authorizers, and those granted only
     * {@code MONEY_SPEND} are members. Both the sweep's drift check and the repair
     * use this, so they cannot disagree about what "in sync" means.
     */
    static ExpectedAccess expectedAccess(
            UUID ownerUuid, List<FirmEmployee> employees, Map<String, EnumSet<RolePermission>> permissionsByRole) {
        Set<UUID> members = new HashSet<>();
        Set<UUID> authorizers = new HashSet<>();
        members.add(ownerUuid);
        authorizers.add(ownerUuid);
        for (FirmEmployee employee : employees) {
            UUID employeeUuid = UUID.fromString(employee.getPlayerUuid());
            EnumSet<RolePermission> permissions =
                    permissionsByRole.getOrDefault(employee.getRoleName(), EnumSet.noneOf(RolePermission.class));
            boolean hasAdmin = permissions.stream().anyMatch(p -> p.grants(RolePermission.MONEY_AUTHORIZE));
            boolean hasFinancial = permissions.stream().anyMatch(p -> p.grants(RolePermission.MONEY_SPEND));
            if (hasAdmin) {
                members.add(employeeUuid);
                authorizers.add(employeeUuid);
            } else if (hasFinancial) {
                members.add(employeeUuid);
            }
        }
        return new ExpectedAccess(members, authorizers);
    }

    /** Firm id → role name → granted permissions. */
    private static Map<Integer, Map<String, EnumSet<RolePermission>>> permissionsByFirmAndRole(
            List<FirmRolePermission> rows) {
        Map<Integer, Map<String, EnumSet<RolePermission>>> byFirm = new HashMap<>();
        for (FirmRolePermission row : rows) {
            if (row.getPermission() == null) continue;
            byFirm.computeIfAbsent(row.getFirmId(), id -> new HashMap<>())
                    .computeIfAbsent(row.getRoleName(), role -> EnumSet.noneOf(RolePermission.class))
                    .add(row.getPermission());
        }
        return byFirm;
    }

    private static Set<UUID> memberUuids(@Nullable List<AccountMember> rows) {
        Set<UUID> uuids = new HashSet<>();
        if (rows != null) {
            for (AccountMember row : rows) uuids.add(row.getMemberUuid());
        }
        return uuids;
    }

    @Override
    public void syncAllFirmAccounts(Integer firmId) {
        for (FirmAccount fa : firmAccounts.listAccountsByFirm(firmId)) {
            syncAccountMembers(firmId, fa.getAccountId());
        }
    }

    @Override
    public void reconcileLinkedAccounts() {
        // Run independently of authorization. Never fail reconciliation on a diagnostic read.
        try {
            if (roles.shadowEnabled()) {
                long started = System.nanoTime();
                long count = roles.shadowDifferences();
                long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                String message = "Firm permissions shadow comparison: " + count
                        + " differences (firm_permission_drift) in " + elapsedMs + " ms";
                if (count == 0) LOG.info(message);
                else LOG.warning(message);
            }
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Firm permission comparison failed", e);
        }
        // The persisted links are the recovery worklist. Scan every pass instead
        // of relying on an exception-time dirty flag: a crash can happen before
        // that flag is written, and an enclosing Business transaction can roll
        // it back after Treasury has already committed some changes.
        // Do not wrap the sweep in a transaction: each retry needs fresh state.
        List<FirmAccount> links = firmAccounts.listActiveAccountLinks();
        for (int from = 0; from < links.size(); from += SWEEP_BATCH) {
            List<FirmAccount> batch = links.subList(from, Math.min(links.size(), from + SWEEP_BATCH));
            for (FirmAccount link : linksNeedingRepair(batch)) {
                repairLink(link.getFirmId(), link.getAccountId());
            }
        }
    }

    /**
     * Finds the links whose Treasury access differs from what the firm's staff should
     * have, with a few batch reads for the whole batch instead of ~9 reads per link
     * (PAR-609). These reads take no lock, so they only pick which links to look at;
     * every repair re-reads its link's state under the firm lock before writing
     * anything. If the batch read fails, every link is checked the old way.
     */
    private List<FirmAccount> linksNeedingRepair(List<FirmAccount> batch) {
        try {
            return drifted(batch);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Batch membership check failed; checking each link individually.", e);
            return batch;
        }
    }

    private List<FirmAccount> drifted(List<FirmAccount> batch) {
        Map<Integer, Firm> firmsById = new HashMap<>();
        for (Firm firm : firms.getFirmsByIds(distinct(batch, FirmAccount::getFirmId))) {
            firmsById.put(firm.getFirmId(), firm);
        }
        // Missing or archived firms are skipped, as the repair would skip them.
        List<FirmAccount> live = batch.stream()
                .filter(link -> {
                    Firm firm = firmsById.get(link.getFirmId());
                    return firm != null && !Boolean.TRUE.equals(firm.getArchived());
                })
                .toList();
        if (live.isEmpty()) return List.of();

        Map<Integer, List<FirmEmployee>> staffByFirm = new HashMap<>();
        for (FirmEmployee employee : staff.listCurrentEmployeesByFirms(distinct(live, FirmAccount::getFirmId))) {
            staffByFirm
                    .computeIfAbsent(employee.getFirmId(), id -> new ArrayList<>())
                    .add(employee);
        }
        Map<Integer, Map<String, EnumSet<RolePermission>>> permissions = staffByFirm.isEmpty()
                ? Map.of()
                : permissionsByFirmAndRole(roles.listFirmRolePermissionsByFirms(List.copyOf(staffByFirm.keySet())));
        List<Integer> accountIds = distinct(live, FirmAccount::getAccountId);
        Map<Integer, Account> accountsById = treasury.getAccountsByIds(accountIds);
        Map<Integer, List<AccountMember>> membersById = treasury.getMembersByAccountIds(accountIds);
        Map<Integer, List<AccountMember>> authorizersById = treasury.getAuthorizersByAccountIds(accountIds);

        Map<Integer, ExpectedAccess> expectedByFirm = new HashMap<>();
        List<FirmAccount> drifted = new ArrayList<>();
        for (FirmAccount link : live) {
            Firm firm = firmsById.get(link.getFirmId());
            UUID owner = UUID.fromString(firm.getProprietorUuid());
            Account account = accountsById.get(link.getAccountId());
            if (account == null) {
                // The Treasury account is gone: nothing here can repair that, so report it
                // once per link instead of retrying it on every pass until an operator acts.
                if (reportedMissingAccounts.add(link.getAccountId())) {
                    LOG.log(
                            Level.WARNING,
                            "Firm " + link.getFirmId() + " links Treasury account " + link.getAccountId()
                                    + ", which does not exist; skipping it until the link is repaired.");
                }
                continue;
            }
            if (!owner.equals(account.getOwnerUuid())) {
                drifted.add(link);
                continue;
            }
            ExpectedAccess expected = expectedByFirm.computeIfAbsent(
                    link.getFirmId(),
                    id -> expectedAccess(
                            owner, staffByFirm.getOrDefault(id, List.of()), permissions.getOrDefault(id, Map.of())));
            if (!expected.members().equals(memberUuids(membersById.get(link.getAccountId())))
                    || !expected.authorizers().equals(memberUuids(authorizersById.get(link.getAccountId())))) {
                drifted.add(link);
            }
        }
        return drifted;
    }

    private static <T> List<Integer> distinct(List<T> items, Function<T, Integer> key) {
        return items.stream().map(key).distinct().toList();
    }

    /** Re-reads one link under its firm's lock and repairs owner and access. */
    private void repairLink(Integer firmId, Integer accountId) {
        ReentrantLock lock = firmSyncLocks.computeIfAbsent(firmId, k -> new ReentrantLock());
        lock.lock();
        try {
            Firm firm = firms.getFirmById(firmId);
            // A disband/archive may have happened since the worklist read.
            if (firm == null
                    || Boolean.TRUE.equals(firm.getArchived())
                    || !firmAccounts.isFirmAccount(firmId, accountId)) {
                return;
            }
            repairAccountOwner(accountId, UUID.fromString(firm.getProprietorUuid()));
            reconcileAccountMembers(firm, accountId);
        } catch (RuntimeException e) {
            LOG.log(
                    Level.WARNING,
                    "Failed to reconcile membership for firm " + firmId + ", account " + accountId
                            + "; will retry on the next pass.",
                    e);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void reassignAccountsToNewProprietor(Integer firmId, UUID newProprietorUuid) {
        ReentrantLock lock = firmSyncLocks.computeIfAbsent(firmId, k -> new ReentrantLock());
        lock.lock();
        try {
            // Read current state under the same lock as recovery. A delayed retry
            // must not restore the owner supplied by an earlier admin command.
            Firm firm = firms.getFirmById(firmId);
            if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
                throw new BadCommandException("Firm not found");
            }
            UUID owner = UUID.fromString(firm.getProprietorUuid());
            for (FirmAccount account : firmAccounts.listAccountsByFirm(firmId)) {
                repairAccountOwner(account.getAccountId(), owner);
                reconcileAccountMembers(firm, account.getAccountId());
            }
        } finally {
            lock.unlock();
        }
    }

    private void repairAccountOwner(int accountId, UUID owner) {
        Account account = treasury.getAccountById(accountId);
        if (account == null) {
            throw new BadCommandException("Linked Treasury account not found: " + accountId);
        }
        if (!owner.equals(account.getOwnerUuid())) {
            treasury.reassignOwner(accountId, owner);
        }
    }

    @Override
    public List<AccountMember> getAccountMembers(Integer firmId, Integer accountId) {
        if (!firmAccounts.isFirmAccount(firmId, accountId)) {
            throw new BadCommandException("This account does not belong to the firm");
        }
        return treasury.getMembers(accountId);
    }

    @Override
    public List<AccountMember> getAccountAuthorizers(Integer firmId, Integer accountId) {
        if (!firmAccounts.isFirmAccount(firmId, accountId)) {
            throw new BadCommandException("This account does not belong to the firm");
        }
        return treasury.getAuthorizers(accountId);
    }

    @Override
    public Integer getFirmIdByAccountId(Integer accountId) {
        return firmAccounts.getFirmIdByAccountId(accountId);
    }
}
