package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import io.paradaux.business.chat.FirmChatService;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmAccount;
import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.internal.model.FirmRoleDefaults;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.internal.model.directdebit.DirectDebitMandate;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmAreaShopService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.business.utils.NameValidator;
import io.paradaux.common.NameReservationErrors;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.ExceedsLimitException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.utils.StringUtils;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jetbrains.annotations.Nullable;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class FirmServiceImpl implements FirmService {

    private static final int FIRM_NAME_LENGTH_LIMIT = 32;
    private static final Logger LOG = Logger.getLogger("Business");

    private final FirmMapper firms;
    private final FirmOwnershipService ownership;
    private final TreasuryApi treasury;
    private final FirmAccountsMapper accounts;
    private final FirmRoleMapper roles;
    /** Lazy-injected to break the FirmService ↔ FirmStaffService cycle. */
    private final Provider<FirmStaffService> staffProvider;
    /** Lazy-injected to break the FirmService ↔ FirmAccountService cycle. */
    private final Provider<FirmAccountService> firmAccountServiceProvider;

    private final FirmConfiguration firmConfig;
    private final FirmAreaShopService areas;
    /** Lazy-injected to break the FirmService ↔ FirmChatService cycle. */
    private final Provider<FirmChatService> chatProvider;

    private final FeatureFlagApi flags;
    private final BusinessMessages messages;

    /** Firms with a disband drain currently running in this JVM (see disbandInternal). */
    private final Set<Integer> draining = ConcurrentHashMap.newKeySet();

    @Inject
    public FirmServiceImpl(
            FirmMapper firms,
            FirmOwnershipService ownership,
            TreasuryApi treasury,
            FirmAccountsMapper accounts,
            FirmRoleMapper roles,
            Provider<FirmStaffService> staffProvider,
            Provider<FirmAccountService> firmAccountServiceProvider,
            FirmConfiguration firmConfig,
            FirmAreaShopService areas,
            Provider<FirmChatService> chatProvider,
            FeatureFlagApi flags,
            BusinessMessages messages) {
        this.firms = firms;
        this.ownership = ownership;
        this.treasury = treasury;
        this.accounts = accounts;
        this.roles = roles;
        this.staffProvider = staffProvider;
        this.firmAccountServiceProvider = firmAccountServiceProvider;
        this.firmConfig = firmConfig;
        this.areas = areas;
        this.chatProvider = chatProvider;
        this.flags = flags;
        this.messages = messages;
    }

    /**
     * Creates a firm with default roles, permissions, and a Treasury account.
     *
     * <p>Wrapped in a JDBC transaction so the local-DB writes (firm, roles,
     * permissions, firm_accounts, default_account_id update) are atomic. The
     * Treasury account creation is external IPC that can't join the JDBC
     * transaction, so if a later DB write fails and the transaction rolls back,
     * the just-created Treasury account would be orphaned. Runtime exceptions
     * inside the guarded block trigger a best-effort archive before the
     * exception propagates and the transaction unwinds (ADT-11).
     *
     * <p>This is not crash-safe (ADT-92): from Treasury's account commit until
     * the Business transaction commits, a JVM/process crash can leave an active
     * BUSINESS account without a firm or firm_accounts link. A commit failure
     * in the transaction interceptor, after this method returns, also bypasses
     * compensation. Linked-account membership reconciliation cannot discover
     * these orphans; operator investigation and cleanup are required. Role and
     * permission writes run before Treasury creation to reduce this window,
     * but remain uncommitted until the entire Business transaction completes.
     */
    @Transactional
    @Override
    public Firm createFirm(String name, UUID actorId) {
        name = name == null ? null : name.replaceAll("^ +| +$", "");
        validateFirmName(name);

        // Acquire before any reads so a waiting create sees the previous
        // transaction's committed firm, including its count and creation time.
        // A DB row lock also serializes callers on different server instances.
        firms.lockCreationForOwner(actorId.toString());

        // Create a blank firm
        Firm firm = new Firm();
        firm.setDisplayName(name);
        firm.setProprietorUuid(actorId.toString());

        // Validation checks, name uniqueness / ownership limit
        if (firms.getFirmsByNameCount(name) > 0) {
            // Archived firms reserve their names until an administrator explicitly releases them.
            throw new ExceedsLimitException("The name '" + name + "' is already taken");
        }

        requireOwnedFirmCapacity(actorId);

        // Throttle rapid firm creation (incl. create/disband cycling) per player (PAR-25).
        if (firmConfig.hasCreateCooldown()) {
            Long since = firms.secondsSinceLastCreation(actorId.toString());
            if (since != null && since < firmConfig.getCreateCooldownSeconds()) {
                long remaining = firmConfig.getCreateCooldownSeconds() - since;
                throw new ExceedsLimitException("You must wait " + remaining + "s before creating another firm.");
            }
        }

        // Put it into the DB to get an ID
        try {
            firms.createFirm(firm);
        } catch (RuntimeException e) {
            NameReservationErrors.userMessage(e).ifPresent(message -> {
                throw new BadCommandException(message);
            });
            throw e;
        }

        // Finish writes that do not need the account ID before external IPC.
        // Failure here rolls back locally without creating a Treasury orphan.
        // Add the default roles
        for (FirmRole role : FirmRoleDefaults.getDefaultRoles(firm.getFirmId())) {
            roles.insertRole(role);
        }

        // Add the default permissions for every role
        if (roles.useGranularDefaults()) {
            for (FirmRolePermission permission : FirmRoleDefaults.getDefaultPermissions(firm.getFirmId())) {
                if (permission.getPermission() == RolePermission.DEFAULT) roles.addRolePermission(permission);
                else roles.addNode(permission);
            }
        } else {
            for (FirmRolePermission permission : FirmRoleDefaults.legacyPermissions(firm.getFirmId())) {
                roles.addRolePermission(permission);
            }
        }

        // Create a treasury account via the TreasuryApi
        Account account;
        String generatedName = name + " Corporate Account";
        try {
            account = treasury.createAccount(AccountType.BUSINESS, actorId, generatedName);
        } catch (RuntimeException conflict) {
            if (!NameReservationErrors.isConflict(conflict)) throw conflict;
            // The generated account name is not the user-selected firm name.
            // Released firms may retain their old financial identity; preserve it
            // and use the new firm's ID for one bounded fallback attempt.
            account = treasury.createAccount(
                    AccountType.BUSINESS, actorId, generatedName + " (" + firm.getFirmId() + ")");
        }

        // Best-effort compensation for exceptions inside this block only.
        // Process death and interceptor commit failures bypass it (see ADT-92 above).
        try {
            // Auto-add the owner as a member + authorizer on the treasury account
            treasury.addMember(account.getAccountId(), actorId, actorId);
            treasury.addAuthorizer(account.getAccountId(), actorId, actorId);

            // Create a record of the firm owning this account
            accounts.insertFirmAccount(firm.getFirmId(), account.getAccountId());

            // Set it as the firm's default treasury account.
            firm.setDefaultAccountId(account.getAccountId());

            // Update the firm with the updated default account.
            firms.updateFirm(firm);
        } catch (RuntimeException ex) {
            compensateOrphanedAccount(account.getAccountId(), ex);
            throw ex;
        }
        return firm;
    }

    /**
     * Best-effort archive of a Treasury account left orphaned when firm creation
     * fails after the account was created. A failure to compensate is logged and
     * attached to the original cause rather than masking it.
     */
    private void compensateOrphanedAccount(int accountId, RuntimeException cause) {
        try {
            treasury.archiveAccount(accountId);
        } catch (RuntimeException cleanupFailure) {
            cause.addSuppressed(cleanupFailure);
            LOG.log(
                    Level.SEVERE,
                    "Failed to archive orphaned Treasury account " + accountId
                            + " after firm creation rolled back; manual cleanup required.",
                    cleanupFailure);
        }
    }

    @Override
    public void requireOwnedFirmCapacity(UUID playerId) {
        if (firmConfig.hasOwnedFirmLimit()
                && firms.getFirmsOwnedByCount(playerId.toString()) >= firmConfig.getOwnedFirmLimit()) {
            throw new ExceedsLimitException("User exceeds firm ownership limit of " + firmConfig.getOwnedFirmLimit());
        }
    }

    // Not @Transactional: the firm-archive DB write must commit BEFORE any
    // money moves (see disbandInternal), which a single enclosing JDBC
    // transaction would prevent (ADT-11).
    @Override
    public DisbandResult disbandFirm(String firmName, UUID actorId) {
        // Archived-inclusive: a disbanded firm must report "already disbanded", not "not found".
        return disbandFirm(getAnyFirmByNameOrId(firmName), actorId);
    }

    @Override
    public DisbandResult disbandFirm(int firmId, UUID actorId) {
        return disbandFirm(getAnyFirmById(firmId), actorId);
    }

    private DisbandResult disbandFirm(Firm firm, UUID actorId) {
        if (firm == null) {
            throw new BadCommandException("Firm not found.");
        }
        requireNotFullyDisbanded(firm, firm.getDisplayName());
        // Applies to a resumed disband too: only the proprietor may finish draining
        // their archived firm (the proprietor lookup is archived-inclusive).
        if (!isProprietor(firm.getFirmId(), actorId)) {
            throw new NoPermissionException("Only the proprietor can disband a firm.");
        }
        return disbandInternal(firm, actorId);
    }

    @Override
    public DisbandResult adminDisbandFirm(String firmName, UUID staffId) {
        Firm firm = getAnyFirmByNameOrId(firmName);
        if (firm == null) {
            throw new BadCommandException("Firm not found: " + firmName);
        }
        requireNotFullyDisbanded(firm, firmName);
        return disbandInternal(firm, staffId);
    }

    @Override
    public Firm adminReleaseFirmName(int firmId) {
        Firm firm = getAnyFirmById(firmId);
        if (firm == null) {
            throw new BadCommandException("Firm not found: " + firmId);
        }
        if (!Boolean.TRUE.equals(firm.getArchived())) {
            throw new BadCommandException("Only disbanded firms can have their names released.");
        }
        if (firms.releaseFirmName(firmId) == 0) {
            throw new BadCommandException(
                    "Firm name is already released or the firm is no longer disbanded: " + firmId);
        }
        return firm;
    }

    @Override
    public boolean isDisbandIncomplete(Firm firm) {
        return Boolean.TRUE.equals(firm.getArchived())
                && !accounts.listAccountsByFirm(firm.getFirmId()).isEmpty();
    }

    /**
     * An archived firm with no accounts left is done — reject it. An archived firm
     * that still has linked accounts is a disband that failed partway through
     * draining, and must stay disbandable or its money is stranded for good.
     */
    private void requireNotFullyDisbanded(Firm firm, String label) {
        if (Boolean.TRUE.equals(firm.getArchived()) && !isDisbandIncomplete(firm)) {
            throw new BadCommandException("Firm already disbanded: " + label);
        }
    }

    /**
     * Shared disband mechanics. The firm is marked disbanded <em>first</em> and
     * that write commits before any balance is moved, so a failure partway
     * through draining can never leave the firm looking alive while its accounts
     * are emptied. Each account is drained, archived, and unlinked
     * independently; a step that fails leaves that account still linked with its
     * balance intact and is reported in the result, never swallowed as success
     * (ADT-11).
     *
     * <p>The drain is resumable: disbanding an already-archived firm that still
     * has linked accounts re-runs it over whatever is left. Every step is
     * idempotent — sweepAll moves the account's balance as read under its row
     * lock, so sweeping an already-emptied account moves nothing; archiving an
     * archived account and unlinking an unlinked one are no-ops — so a retry, or
     * two drains racing each other, can never pay the proprietor twice.
     */
    private DisbandResult disbandInternal(Firm firm, UUID actorId) {
        int firmId = firm.getFirmId();
        // One drain per firm at a time in this JVM. Not needed for conservation (see
        // above), but two interleaved drains would each report the other's
        // half-finished accounts as failures.
        if (!draining.add(firmId)) {
            throw new BadCommandException("A disband of " + firm.getDisplayName() + " is already in progress.");
        }
        try {
            return drain(firm, actorId);
        } finally {
            draining.remove(firmId);
        }
    }

    /**
     * A disband sweeps and archives each account, which would silently discard an
     * overdrawn one; refuse it up front, naming the account (ADT-302).
     */
    private void requireNoNegativeAccounts(List<FirmAccount> firmAccountList) {
        if (firmAccountList.isEmpty()) {
            return;
        }
        List<Integer> ids =
                firmAccountList.stream().map(FirmAccount::getAccountId).toList();
        Map<Integer, BigDecimal> balances = treasury.getBalancesByIds(ids);
        for (Integer id : ids) {
            String negative = negativeMessage(id, balances == null ? null : balances.get(id));
            if (negative != null) {
                throw new BadCommandException(negative);
            }
        }
    }

    /** The refusal text for an overdrawn account, or {@code null} when it is not overdrawn. */
    private String negativeBalanceMessage(int accountId) {
        Map<Integer, BigDecimal> balances = treasury.getBalancesByIds(List.of(accountId));
        return negativeMessage(accountId, balances == null ? null : balances.get(accountId));
    }

    private String negativeMessage(int accountId, BigDecimal balance) {
        if (balance == null || balance.signum() >= 0) {
            return null;
        }
        Account account = treasury.getAccountById(accountId);
        String label = account != null && account.getDisplayName() != null
                ? account.getDisplayName() + " (#" + accountId + ")"
                : "#" + accountId;
        return "Account " + label + " has a negative balance. Clear it before disbanding the firm.";
    }

    /** Tells each payer their direct debit ended with the firm, as a firm cancellation does. */
    private void notifyPayersOfCancelledMandates(Firm firm, List<DirectDebitMandate> cancelled) {
        for (DirectDebitMandate mandate : cancelled) {
            try {
                messages.send(
                        UUID.fromString(mandate.getPayerUuid()),
                        "business.debit.notify.cancelled-by-firm",
                        "id",
                        mandate.getMandateId(),
                        "firm",
                        firm.getDisplayName());
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Could not notify the payer of cancelled mandate " + mandate.getMandateId(), e);
            }
        }
    }

    private DisbandResult drain(Firm firm, UUID actorId) {
        UUID proprietorUuid = UUID.fromString(firm.getProprietorUuid());
        boolean resumed = Boolean.TRUE.equals(firm.getArchived());

        // Snapshot the linked accounts and resolve the payout target before any
        // destructive step — a failure here aborts cleanly with no money moved
        // and the firm still active.
        List<FirmAccount> firmAccountList = accounts.listAccountsByFirm(firm.getFirmId());
        Account personal = treasury.resolveOrCreatePersonal(proprietorUuid);

        // Mark disbanded first (auto-commits — this method isn't @Transactional)
        // so money only ever moves once the firm is durably archived. The archive
        // is a conditional UPDATE (WHERE is_archived = 0), so this is also the
        // atomic gate that serialises concurrent first-time disbands: whoever flips
        // the flag (1 row affected) owns the drain; a loser that sees 0 rows
        // short-circuits here, before touching any balance, and leaves it to the
        // winner (business/behaviour/0002). A resumed disband skips the gate — the
        // flag was flipped by the run it is finishing. The owner comparison rejects
        // stale snapshots; archived ownership stays fixed for every resumed sweep.
        if (!resumed) {
            requireNoNegativeAccounts(firmAccountList);
            FirmOwnershipService.DisbandOutcome outcome =
                    ownership.disband(firm.getFirmId(), firm.getProprietorUuid(), actorId);
            if (!outcome.archived()) {
                Firm current = firms.getFirmById(firm.getFirmId());
                if (current == null
                        || !Boolean.TRUE.equals(current.getArchived())
                        || !proprietorUuid.toString().equalsIgnoreCase(current.getProprietorUuid())) {
                    throw new BadCommandException("Firm ownership changed; disband was not performed. Try again.");
                }
                LOG.log(
                        Level.FINE,
                        "Firm {0} was already archived by a concurrent disband; skipping drain.",
                        firm.getFirmId());
                return new DisbandResult(true, List.of());
            }
            // The firm no longer exists for its members: drop them out of its chat.
            chatProvider.get().membershipChanged(firm.getFirmId());
            notifyPayersOfCancelledMandates(firm, outcome.cancelledMandates());
        }

        List<Integer> undrained = new ArrayList<>();
        for (FirmAccount fa : firmAccountList) {
            try {
                // Sweep the account's FRESHLY LOCKED balance rather than a
                // read-snapshot-then-transfer: sweepAll reads the amount under the same
                // FOR UPDATE lock that guards the move, so a credit landing after a
                // snapshot can't leave a residual behind in the archived firm account
                // (conservation stays exact). Mirrors the treasury-rest-api disband
                // sweep (TransferService.sweepAll) so both engines drain identically
                // (business/behaviour/0003).
                treasury.sweepAll(
                        fa.getAccountId(), personal.getAccountId(), "Firm disbanded", proprietorUuid, "BusinessPlugin");
                // An overdrawn account is never archived: sweepAll moves nothing for it. This
                // re-read also covers a resumed run and a balance that changed after the
                // up-front check.
                String negative = negativeBalanceMessage(fa.getAccountId());
                if (negative != null) {
                    undrained.add(fa.getAccountId());
                    LOG.log(
                            Level.WARNING,
                            negative + " Firm " + firm.getFirmId()
                                    + " stays linked to it until the disband is re-run.");
                    continue;
                }
                treasury.archiveAccount(fa.getAccountId());
                accounts.removeFirmAccount(firm.getFirmId(), fa.getAccountId());
            } catch (RuntimeException ex) {
                // Leave this account linked so re-running the disband can finish
                // draining it; don't strand the rest. Reported to the caller below.
                undrained.add(fa.getAccountId());
                LOG.log(
                        Level.WARNING,
                        "Failed to drain/archive account " + fa.getAccountId()
                                + " while disbanding firm " + firm.getFirmId()
                                + "; it stays linked until the disband is re-run.",
                        ex);
            }
        }
        return new DisbandResult(resumed, List.copyOf(undrained));
    }

    @Transactional
    @Override
    public void updateDefaultAccount(Integer firmId, Integer accountId) {
        Firm update = new Firm();
        update.setFirmId(firmId);
        update.setDefaultAccountId(accountId);
        firms.updateFirm(update);
    }

    @Override
    public List<Firm> listAllFirms(int page, int pageSize) {
        if (page < 1) page = 1;
        if (pageSize < 1) pageSize = 25; // sane default
        long requestedOffset = (long) (page - 1) * pageSize;
        if (requestedOffset > Integer.MAX_VALUE) return List.of();
        int offset = (int) requestedOffset;
        return firms.listAllFiltered(pageSize, offset, false);
    }

    @Override
    public List<Firm> listOwnedOrMemberFirms(UUID playerId) {
        return firms.listOwnedOrMemberFirms(playerId.toString());
    }

    @Override
    public void updateFirmHq(String firmName, String plotName, UUID actorId) {
        updateFirmHq(getFirmByNameOrId(firmName), plotName, actorId);
    }

    @Override
    public void updateFirmHq(int firmId, String plotName, UUID actorId) {
        updateFirmHq(getFirmById(firmId), plotName, actorId);
    }

    private void updateFirmHq(Firm firm, String plotName, UUID actorId) {
        if (firm == null) {
            throw new BadCommandException("Firm not found.");
        }
        if (!staffProvider.get().hasPermission(firm.getFirmId(), actorId, RolePermission.PROFILE_HQ)) {
            throw new NoPermissionException("You don't have permission to manage this firm.");
        }
        // Reject HQ regions the region provider (Realty) doesn't recognise so
        // firms can't claim arbitrary/nonexistent plots. Fails open when no
        // provider is installed (ADT-37). The admin override (adminSetHq) is
        // intentionally exempt.
        if (!areas.isValidPlot(plotName)) {
            throw new BadCommandException("'" + plotName + "' is not a valid HQ region.");
        }
        Firm updatedFirm = new Firm();
        updatedFirm.setFirmId(firm.getFirmId());
        updatedFirm.setHqRegion(plotName);
        firms.updateFirm(updatedFirm);
    }

    @Override
    public void updateFirmDiscord(String firmName, String url, UUID actorId) {
        updateFirmDiscord(getFirmByNameOrId(firmName), url, actorId);
    }

    @Override
    public void updateFirmDiscord(int firmId, String url, UUID actorId) {
        updateFirmDiscord(getFirmById(firmId), url, actorId);
    }

    private void updateFirmDiscord(Firm firm, String url, UUID actorId) {
        if (firm == null) {
            throw new BadCommandException("Firm not found.");
        }
        if (!staffProvider.get().hasPermission(firm.getFirmId(), actorId, RolePermission.PROFILE_DISCORD)) {
            throw new NoPermissionException("You don't have permission to manage this firm.");
        }
        // Validate server-side too (ADT discord-url-unvalidated-to-ui): this value is
        // read directly from the DB and rendered by the explorer + /firm info, so an
        // unvalidated string (javascript: URL, MiniMessage/HTML) would be a stored
        // injection vector. A blank value clears the link.
        if (url != null && !url.isBlank() && !url.matches(NameValidator.DISCORD_INVITE_REGEX)) {
            throw new BadCommandException("Invalid Discord invite URL — must be https://discord.gg/<code>.");
        }
        Firm updatedFirm = new Firm();
        updatedFirm.setFirmId(firm.getFirmId());
        updatedFirm.setDiscordUrl(url);
        firms.updateFirm(updatedFirm);
    }

    /**
     * Promotes a player to proprietor. Internal mutator — must only be called
     * after a transfer has been successfully accepted/confirmed; callers are
     * responsible for that gating since the new proprietor is, by definition,
     * not yet authorized as the proprietor.
     */
    @Override
    public int updateProprietor(Integer firmId, UUID playerId) {
        // The same handover as the admin transfer; the incoming owner is the actor of a
        // consented transfer.
        int revokedKeys = ownership.consentHandover(firmId, playerId).revokedKeys();
        // The outgoing proprietor is no longer a member: re-check the firm's chat.
        chatProvider.get().membershipChanged(firmId);
        return revokedKeys;
    }

    // ---- Staff/DOC administrative overrides (PAR-11) -------------------------

    /**
     * Renames a firm. The row change commits on its own (see {@link #renameFirmRow}); only then, and
     * only while the name namespace is enforced, are the firm's corporate account labels brought in
     * line, through Treasury's own connection. A relabel that fails is logged and never fails the rename.
     */
    @Override
    public Firm renameFirm(String firmName, String newName) {
        Renamed renamed = renameFirmRow(firmName, newName);
        if (NameNamespaceFlags.isEnforcing(flags::isEnabled)) {
            new CorporateAccountLabels(accounts, treasury)
                    .relabel(
                            renamed.firm().getFirmId(),
                            renamed.oldName(),
                            renamed.firm().getDisplayName());
        }
        return renamed.firm();
    }

    /** A renamed firm, with the name it had before. */
    public record Renamed(Firm firm, String oldName) {}

    /**
     * The database half of {@link #renameFirm}, in its own transaction: today's rename, unchanged.
     * Public like every other transactional method here, so it is intercepted the same way.
     */
    @Transactional
    public Renamed renameFirmRow(String firmName, String newName) {
        newName = newName == null ? null : newName.replaceAll("^ +| +$", "");
        Firm firm = getFirmByNameOrId(firmName);
        if (firm == null) {
            throw new BadCommandException("Firm not found: " + firmName);
        }
        validateFirmName(newName);
        // Allow a no-op/case rename of the firm itself; only reject collisions with a *different* firm.
        if (!newName.equalsIgnoreCase(firm.getDisplayName()) && firms.getFirmsByNameCount(newName) > 0) {
            throw new ExceedsLimitException("Firm with name '" + newName + "' already exists");
        }
        Firm update = new Firm();
        update.setFirmId(firm.getFirmId());
        update.setDisplayName(newName);
        try {
            firms.updateFirm(update);
        } catch (RuntimeException e) {
            NameReservationErrors.userMessage(e).ifPresent(message -> {
                throw new BadCommandException(message);
            });
            throw e;
        }
        String oldName = firm.getDisplayName();
        firm.setDisplayName(newName);
        return new Renamed(firm, oldName);
    }

    @Override
    public void adminSetHq(String firmName, String plotName) {
        Firm firm = requireFirm(firmName);
        Firm update = new Firm();
        update.setFirmId(firm.getFirmId());
        update.setHqRegion(plotName);
        firms.updateFirm(update);
    }

    @Override
    public void adminSetDiscord(String firmName, String url) {
        Firm firm = requireFirm(firmName);
        Firm update = new Firm();
        update.setFirmId(firm.getFirmId());
        update.setDiscordUrl(url);
        firms.updateFirm(update);
    }

    /** Commit the handover before cross-plugin writes; persisted links drive recovery. */
    @Override
    public void adminSetProprietor(String firmName, UUID newProprietor, UUID actorId) {
        Firm firm = requireFirm(firmName);
        ownership.transfer(firm.getFirmId(), newProprietor, actorId);
        try {
            firmAccountServiceProvider.get().reassignAccountsToNewProprietor(firm.getFirmId(), newProprietor);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Firm " + firm.getFirmId() + " transferred; account reconciliation pending", e);
            throw new BadCommandException("Firm ownership changed, but account access is still being repaired. "
                    + "Automatic reconciliation will retry; you can also rerun this command.");
        } finally {
            chatProvider.get().membershipChanged(firm.getFirmId());
        }
    }

    private Firm requireFirm(String firmName) {
        Firm firm = getFirmByNameOrId(firmName);
        if (firm == null) {
            throw new BadCommandException("Firm not found: " + firmName);
        }
        return firm;
    }

    /** Format, length and moderation checks shared by create and rename. */
    private void validateFirmName(String name) {
        if (name == null || name.length() > FIRM_NAME_LENGTH_LIMIT) {
            throw new BadCommandException("This firm name is too long");
        }
        if (StringUtils.startsWithNumber(name)) {
            throw new BadCommandException("Firm names cannot start with a number.");
        }
        if (!NameValidator.isValidFirmName(name)) {
            throw new BadCommandException(
                    "Firm name must be 2–32 characters of letters, digits, space, underscore, hyphen, or period.");
        }
        if (NameValidator.containsBlockedTerm(name, firmConfig.getBlockedNameTerms())) {
            throw new BadCommandException(
                    "This firm name contains a blocked word or phrase. Please choose another name.");
        }
    }

    @Override
    public boolean isProprietor(String firmName, UUID playerId) {
        return firms.isProprietorByFirmName(firmName, playerId.toString());
    }

    @Override
    public boolean isProprietor(Integer firmId, UUID playerId) {
        return firms.isProprietorByFirmId(firmId, playerId.toString());
    }

    @Override
    public boolean isActiveProprietor(Integer firmId, UUID playerId) {
        return firms.isActiveProprietorByFirmId(firmId, playerId.toString());
    }

    @Override
    public List<Firm> listAllActiveFirms() {
        return firms.listAllActive();
    }

    @Override
    @Nullable
    public Firm getFirmByNameOrId(String input) {
        Firm firm = getAnyFirmByNameOrId(input);
        // Disbanded firms must stop resolving for command/action paths so they can't
        // be operated on after disband (PAR-87).
        return (firm == null || Boolean.TRUE.equals(firm.getArchived())) ? null : firm;
    }

    @Override
    public Firm getFirmById(int firmId) {
        // Active-only, mirroring getFirmByNameOrId (ADT-99): disbanded firms stop
        // resolving on command/action paths.
        Firm firm = firms.getFirmById(firmId);
        return (firm == null || Boolean.TRUE.equals(firm.getArchived())) ? null : firm;
    }

    @Override
    @Nullable
    public Firm getAnyFirmById(int firmId) {
        // Archived-inclusive: the raw mapper returns disbanded firms too (ADT-96).
        return firms.getFirmById(firmId);
    }

    @Override
    @Nullable
    public Firm getAnyFirmByName(String name) {
        return firms.getFirmByName(name);
    }

    @Override
    @Nullable
    public Firm getAnyFirmByNameOrId(String input) {
        if (input != null && !input.isEmpty() && input.chars().allMatch(Character::isDigit)) {
            try {
                return firms.getFirmById(Integer.parseInt(input));
            } catch (NumberFormatException outOfRange) {
                // An all-digits string too large for an int can't be a valid
                // firm id — don't let it bubble up as an uncaught exception (ADT-56).
                return null;
            }
        }
        return firms.getFirmByName(input);
    }
}
