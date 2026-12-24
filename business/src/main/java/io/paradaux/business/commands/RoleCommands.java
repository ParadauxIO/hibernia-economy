package io.paradaux.business.commands;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmRoleService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.List;
import java.util.UUID;
import org.bukkit.entity.Player;

@Singleton
@Command({"db", "democracybusiness", "business", "firm", "company"})
public class RoleCommands implements CommandHandler {

    private final FirmRoleService roles;
    private final FirmConfiguration config;
    private final FirmService firms;
    private final BusinessMessages message;
    private final FeatureFlagApi flags;

    @Inject
    public RoleCommands(
            FirmRoleService roles,
            BusinessMessages message,
            FirmConfiguration config,
            FirmService firms,
            FeatureFlagApi flags) {
        this.config = config;
        this.firms = firms;
        this.roles = roles;
        this.message = message;
        this.flags = flags;
    }

    @Route("role create <firm> <role> <order>")
    @Route("staff role create <firm> <role> <order>")
    @Permission("business.staff.role.create")
    @Async
    @Description("Creates a role with default permissions")
    public void createRole(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("role") String role,
            @Arg("order") Integer order) {
        String firm = firmRef.value();
        UUID actor = sender.getUniqueId();
        roles.createRole(firm, role, order, actor);
        message.send(sender, "business.staff.role.create.sender", "role", role, "firm", firm);
    }

    @Route("role rename <firm> <role> <newname>")
    @Route("staff role rename <firm> <role> <newname>")
    @Permission("business.staff.role.rename")
    @Async
    @Description("Rename an existing role")
    public void renameRole(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("role") String oldName,
            @Arg("newname") String newName) {
        String firm = firmRef.value();
        UUID actor = sender.getUniqueId();
        roles.renameRole(firm, oldName, newName, actor);
        message.send(sender, "business.staff.role.rename.sender", "oldRole", oldName, "newRole", newName, "firm", firm);
    }

    @Route("role delete <firm> <role>")
    @Route("staff role delete <firm> <role>")
    @Permission("business.staff.role.delete")
    @Async
    @Description("Deletes a role and associated permissions")
    public void deleteRole(@Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("role") String role) {
        String firm = firmRef.value();
        UUID actor = sender.getUniqueId();
        roles.deleteRole(firm, role, actor);
        message.send(sender, "business.staff.role.delete.sender", "role", role, "firm", firm);
    }

    @Route("role permission add <firm> <role> <permission>")
    @Route("staff role permission add <firm> <role> <permission>")
    @Permission("business.staff.role.permission.add")
    @Async
    @Description("Add a permission to a role")
    public void addRolePermission(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("role") String role,
            @Arg("permission") RolePermission permission) {
        String firm = firmRef.value();
        UUID actor = sender.getUniqueId();
        roles.addRolePermission(firm, role, permission.getNode(), actor);
        message.send(
                sender,
                "business.staff.role.add-permission.sender",
                "permission",
                permission,
                "role",
                role,
                "firm",
                firm);
    }

    @Route("role permission remove <firm> <role> <permission>")
    @Route("staff role permission remove <firm> <role> <permission>")
    @Permission("business.staff.role.permission.remove")
    @Async
    @Description("Remove a permission from a role")
    public void removeRolePermission(
            @Sender Player sender,
            @Arg("firm") FirmName firmRef,
            @Arg("role") String role,
            @Arg("permission") RolePermission permission) {
        String firm = firmRef.value();
        UUID actor = sender.getUniqueId();
        roles.removeRolePermission(firm, role, permission.getNode(), actor);
        message.send(
                sender,
                "business.staff.role.remove-permission.sender",
                "permission",
                permission,
                "role",
                role,
                "firm",
                firm);
    }

    @Route("role list <firm>")
    @Route("staff role list <firm>")
    @Permission("business.staff.role.list")
    @Async
    public void listFirmRoles(@Sender Player sender, @Arg("firm") FirmName firmRef) {
        String firm = firmRef.value();
        List<FirmRole> firmRoles = roles.getFirmRoles(firm, sender.getUniqueId());
        message.send(sender, "business.staff.role.list.header", "firm", firm);

        if (flags.isEnabled("business.permissions.enabled") && config.hasSalesExplorerUrl()) {
            String name = firms.getFirmByNameOrId(firm).getDisplayName();
            String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
            message.send(
                    sender,
                    "business.staff.role.editor",
                    "url",
                    config.getSalesExplorerUrl().replaceAll("/+$", "") + "/firms/" + encoded + "/access");
        }
        for (FirmRole role : firmRoles) {
            message.send(
                    sender,
                    "business.staff.role.list.line",
                    "firm",
                    firm,
                    "role",
                    role.getRoleName(),
                    "ordinal",
                    role.getRoleRankOrder());
        }
    }

    @Route("role permission list <firm> <role>")
    @Route("staff role permission list <firm> <role>")
    @Permission("business.staff.role.permission.list")
    @Async
    public void listFirmRolePermissions(
            @Sender Player sender, @Arg("firm") FirmName firmRef, @Arg("role") String role) {
        String firm = firmRef.value();
        List<FirmRolePermission> permissions = roles.getFirmRolePermissions(firm, role, sender.getUniqueId());
        message.send(sender, "business.staff.role.permission.list.header", "role", role, "firm", firm);

        for (int i = 0; i < permissions.size(); i++) {
            FirmRolePermission permission = permissions.get(i);
            message.send(
                    sender,
                    "business.staff.role.permission.list.line",
                    "ordinal",
                    i + 1,
                    "permission",
                    permission.getPermission().toString());
        }
    }
}
