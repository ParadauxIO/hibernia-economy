package io.paradaux.business.commands;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmEmployee;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.business.utils.DateUtils;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.commander.spi.RouteVisibility;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;
// Every staff command hits the DB and is annotated @Async to avoid main-thread blocking.
import org.bukkit.entity.Player;

@Slf4j
@Singleton
@Command({"db", "democracybusiness", "business", "firm", "company"})
public class StaffCommands implements CommandHandler, RouteVisibility {
    @Override
    public boolean visible(org.bukkit.command.CommandSender sender, String pattern) {
        return !(pattern.startsWith("access ") || pattern.startsWith("assign ") || pattern.startsWith("staff assign "))
                || flags.isEnabled("business.permissions.enabled");
    }

    private final FirmPlayerService players;
    private final FirmStaffService staff;
    private final FirmService firms;
    private final FirmNotificationService notifications;
    private final BusinessMessages message;
    private final FeatureFlagApi flags;

    @Inject
    public StaffCommands(
            FirmPlayerService players,
            FirmStaffService staff,
            FirmService firms,
            FirmNotificationService notifications,
            BusinessMessages message,
            FeatureFlagApi flags) {
        this.players = players;
        this.staff = staff;
        this.firms = firms;
        this.notifications = notifications;
        this.message = message;
        this.flags = flags;
    }

    private Set<String> actions(String firm, FirmPlayer player) {
        var f = firms.getFirmByNameOrId(firm);
        if (f == null) return Set.of();
        String name = staff.getCurrentRole(f.getFirmId(), player.getUniqueId());
        return name == null ? Set.of() : staff.roleActions(f.getFirmId(), name);
    }

    private void report(Player sender, String firm, FirmPlayer player, Set<String> before) {
        if (!flags.isEnabled("business.permissions.enabled")) return;
        var after = actions(firm, player);
        var gained = new TreeSet<>(after);
        gained.removeAll(before);
        var lost = new TreeSet<>(before);
        lost.removeAll(after);
        message.send(
                sender,
                "business.staff.delta",
                "gained",
                gained.isEmpty() ? "none" : String.join(", ", gained),
                "lost",
                lost.isEmpty() ? "none" : String.join(", ", lost));
    }

    @Route("staff assign <firm> <user> <role>")
    @Route("assign <firm> <user> <role>")
    @Permission("business.staff.promote")
    @Async
    @Description("Assign an employee directly to a non-owner role")
    public void assign(
            @Sender Player sender,
            @Arg("firm") FirmName ref,
            @Arg("user") FirmPlayer target,
            @Arg("role") String role) {
        var previous = actions(ref.value(), target);
        staff.assignRole(ref.value(), target.getUniqueId(), role, sender.getUniqueId());
        report(sender, ref.value(), target, previous);
        message.send(sender, "business.staff.assigned", "target", target.getCurrentName(), "role", role);
    }

    @Route("access <firm> <user> <action>")
    @Permission("business.staff.role.list")
    @Async
    @Description("Explain a firm permission for an employee")
    public void access(
            @Sender Player sender,
            @Arg("firm") FirmName ref,
            @Arg("user") FirmPlayer target,
            @Arg("action") RolePermission grant) {
        if (!flags.isEnabled("business.permissions.enabled"))
            throw new BadCommandException("Permission inspection is not enabled yet.");
        Firm firm = firms.getFirmByNameOrId(ref.value());
        if (firm == null) throw new BadCommandException("Firm not found.");
        int id = firm.getFirmId();
        if (!firms.isProprietor(id, sender.getUniqueId()) && !staff.isEmployedBy(id, sender.getUniqueId()))
            throw new NoPermissionException("Firm members only.");
        if (!grant.actions().contains(grant))
            throw new BadCommandException("Check an individual action, such as finance.read or chestshop.create.");
        var player = target.getUniqueId();
        String role = firms.isProprietor(id, player) ? "Proprietor" : staff.getCurrentRole(id, player);
        message.send(
                sender,
                "business.staff.access",
                "target",
                target.getCurrentName(),
                "role",
                role == null ? "No role" : role,
                "action",
                grant.getNode(),
                "result",
                staff.hasPermission(id, player, grant) ? "Granted" : "Missing");
    }

    @Route("staff fire <firm> <user>")
    @Route("fire <firm> <user>")
    @Permission("business.staff.fire")
    @Async
    @Description("Fire a user from a firm you control")
    public void fire(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("user") FirmPlayer target) {
        String firm = firmRef.value();
        staff.fireEmployee(firm, target.getUniqueId(), sender.getUniqueId());
        message.send(sender, "business.staff.fire.sender", "target", target.getCurrentName(), "firm", firm);

        if (players.isOnline(target)) {
            message.send(target, "business.staff.fire.target", "firm", firm, "sender", sender.getName());
        }
        // Tell the rest of the firm; the fired player already got the direct message above.
        Firm f = firms.getFirmByNameOrId(firm);
        if (f != null) {
            notifications.notifyFirmExcept(
                    f.getFirmId(),
                    target.getUniqueId(),
                    "business.staff.fire.staff-broadcast",
                    "target",
                    target.getCurrentName(),
                    "firm",
                    f.getDisplayName());
        }
    }

    @Route("resign <firm>")
    @Permission("business.staff.resign")
    @Async
    @Description("Resign from a firm")
    public void resign(@Sender Player sender, @Arg("firm") FirmName firmRef) {
        String firm = firmRef.value();
        staff.resignFromFirm(firm, sender.getUniqueId());
        message.send(sender, "business.staff.resign.sender", "firm", firm);
        // The resigner has already left the firm, so they're no longer a recipient.
        Firm f = firms.getFirmByNameOrId(firm);
        if (f != null) {
            notifications.notifyFirm(
                    f.getFirmId(),
                    "business.staff.resign.staff-broadcast",
                    "target",
                    sender.getName(),
                    "firm",
                    f.getDisplayName());
        }
    }

    @Route("staff promote <firm> <user>")
    @Permission("business.staff.promote")
    @Async
    @Description("Promote user to next role")
    public void promote(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("user") FirmPlayer target) {
        String firm = firmRef.value();
        log.debug("promote: firm={} target={}", firm, target.getCurrentName());
        var previous = actions(firmRef.value(), target);
        String nextRole = staff.promoteEmployee(firm, target.getUniqueId(), sender.getUniqueId());
        report(sender, firmRef.value(), target, previous);
        message.send(
                sender,
                "business.staff.promote.sender",
                "target",
                target.getCurrentName(),
                "firm",
                firm,
                "role",
                nextRole);

        if (players.isOnline(target)) {
            message.send(
                    target,
                    "business.staff.promote.target",
                    "role",
                    nextRole,
                    "sender",
                    sender.getName(),
                    "firm",
                    firm);
        }

        // Firm-wide visibility; the promoted player already got the direct message above.
        Firm f = firms.getFirmByNameOrId(firm);
        if (f != null) {
            notifications.notifyFirmExcept(
                    f.getFirmId(),
                    target.getUniqueId(),
                    "business.staff.promote.staff-broadcast",
                    "target",
                    target.getCurrentName(),
                    "role",
                    nextRole,
                    "firm",
                    f.getDisplayName());
        }
    }

    @Route("staff demote <firm> <user>")
    @Permission("business.staff.demote") // as per spec; feels like a typo but preserving
    @Async
    @Description("Demote user to previous role")
    public void demote(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("user") FirmPlayer target) {
        String firm = firmRef.value();
        log.debug("demote: firm={} target={}", firm, target.getCurrentName());
        var previous = actions(firmRef.value(), target);
        String nextRole = staff.demoteEmployee(firm, target.getUniqueId(), sender.getUniqueId());
        report(sender, firmRef.value(), target, previous);
        message.send(
                sender,
                "business.staff.demote.sender",
                "target",
                target.getCurrentName(),
                "firm",
                firm,
                "role",
                nextRole);

        if (players.isOnline(target)) {
            message.send(
                    target, "business.staff.demote.target", "role", nextRole, "sender", sender.getName(), "firm", firm);
        }
        // Firm-wide visibility; the demoted player already got the direct message above.
        Firm f = firms.getFirmByNameOrId(firm);
        if (f != null) {
            notifications.notifyFirmExcept(
                    f.getFirmId(),
                    target.getUniqueId(),
                    "business.staff.demote.staff-broadcast",
                    "target",
                    target.getCurrentName(),
                    "role",
                    nextRole,
                    "firm",
                    f.getDisplayName());
        }
    }

    @Route("staff list <firm>")
    @Permission("business.staff.list") // as per spec
    @Async
    @Description("List staff within a firm you own or manage")
    public void listStaff(@Sender Player sender, @Arg("firm") FirmName firmRef) {
        String firm = firmRef.value();
        List<FirmEmployee> employees = staff.getCurrentEmployees(firm);

        message.send(sender, "business.staff.list.header", "firm", firm);
        for (int i = 0; i < employees.size(); i++) {
            FirmEmployee e = employees.get(i);
            // economy_players is populated on join (by Treasury) — staff imported via
            // TreasuryIngest whose UUIDs haven't logged in yet have no row.
            // Fall back to the raw UUID rather than crashing the listing.
            String employeeName = players.findByUuid(e.getPlayerUuid())
                    .map(FirmPlayer::getCurrentName)
                    .orElse(e.getPlayerUuid());
            String date = DateUtils.localDateToAmericanDateString(e.getJoinedAt());
            message.send(
                    sender,
                    "business.staff.list.line",
                    "ordinal",
                    i + 1,
                    "role",
                    e.getRoleName(),
                    "date",
                    date,
                    "name",
                    employeeName);
        }
    }
}
