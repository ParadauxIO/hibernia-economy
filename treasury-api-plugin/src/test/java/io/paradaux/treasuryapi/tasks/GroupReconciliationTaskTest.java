package io.paradaux.treasuryapi.tasks;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.mappers.ExplorerGroupMapper;
import io.paradaux.treasuryapi.model.SyncedGroup;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.matcher.NodeMatcher;
import net.luckperms.api.node.matcher.NodeMatcherFactory;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.query.QueryOptions;
import net.luckperms.api.util.Tristate;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GroupReconciliationTaskTest {
    private final ExplorerGroupMapper mapper = mock(ExplorerGroupMapper.class);
    private final LuckPerms lp = mock(LuckPerms.class, RETURNS_DEEP_STUBS);
    private final QueryOptions options = mock(QueryOptions.class);
    private final UUID id = UUID.randomUUID();
    private final User user = mock(User.class, RETURNS_DEEP_STUBS);
    private TreasuryAPI plugin;
    private GroupReconciliationTask task;

    @BeforeEach
    void setup() {
        plugin = mock(TreasuryAPI.class, RETURNS_DEEP_STUBS);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("lp-test"));
        task = new GroupReconciliationTask(plugin, mapper, lp);
        SyncedGroup group = new SyncedGroup();
        group.setGroupId(1);
        group.setLuckpermsNode("group.staff");
        when(mapper.listSyncedGroups()).thenReturn(List.of(group));
        when(mapper.listAccountGroups()).thenReturn(List.of("staff"));
        when(lp.getGroupManager().loadAllGroups()).thenReturn(CompletableFuture.completedFuture(null));
        when(lp.getUserManager().getUniqueUsers()).thenReturn(CompletableFuture.completedFuture(Set.of(id)));
        // Every storage search finds the user unless a test narrows it.
        doReturn(CompletableFuture.completedFuture(Map.of(id, List.of())))
                .when(lp.getUserManager())
                .searchAll(any());
        when(lp.getUserManager().loadUser(id)).thenReturn(CompletableFuture.completedFuture(user));
        when(lp.getContextManager().getStaticQueryOptions()).thenReturn(options);
    }

    @Test
    void normalizesNamesAndNodes() {
        assertEquals("group.vip", GroupReconciliationTask.nodeKey(" GROUP.VIP "));
        assertEquals("group.vip", GroupReconciliationTask.nodeKey("VIP"));
        assertEquals("treasury.staff", GroupReconciliationTask.nodeKey("Treasury.Staff"));
        assertThrows(IllegalArgumentException.class, () -> GroupReconciliationTask.nodeKey(" "));
    }

    @Test
    void membershipUsesResolvedInheritanceNotSyntheticPermission() {
        Group group = mock(Group.class);
        when(group.getName()).thenReturn("staff");
        when(user.getInheritedGroups(options)).thenReturn(List.of(group));
        assertTrue(GroupReconciliationTask.matches(user, "STAFF", options));
        verify(user, never()).getCachedData();
    }

    @Test
    void permissionNodesRespectEffectiveDeny() {
        when(user.getCachedData().getPermissionData(options).checkPermission("treasury.staff"))
                .thenReturn(Tristate.FALSE);
        assertFalse(GroupReconciliationTask.matches(user, "treasury.staff", options));
        when(user.getCachedData().getPermissionData(options).checkPermission("treasury.staff"))
                .thenReturn(Tristate.TRUE);
        assertTrue(GroupReconciliationTask.matches(user, "treasury.staff", options));
    }

    @Test
    void emptyResolvedMembershipRevokesFinalMemberInBothSurfaces() {
        when(mapper.listLuckpermsMemberUuids(1)).thenReturn(List.of(id));
        when(mapper.listAccountGroupMembers("staff")).thenReturn(List.of(id));
        when(user.getInheritedGroups(options)).thenReturn(List.of());
        task.run();
        verify(mapper).removeLuckpermsMember(1, id);
        verify(mapper).removeAccountGroupMember("staff", id);
        verify(mapper, never()).refreshLuckpermsMember(anyInt(), any(), anyString());
    }

    @Test
    void effectiveMemberIsRefreshedInBothSurfaces() {
        Group group = mock(Group.class);
        when(group.getName()).thenReturn("staff");
        when(user.getInheritedGroups(options)).thenReturn(List.of(group));
        task.run();
        verify(mapper).refreshLuckpermsMember(1, id, "group.staff");
        verify(mapper).refreshAccountGroupMember("staff", id);
        verify(user).auditTemporaryNodes();
        verify(lp.getUserManager()).cleanupUser(user);
    }

    @Test
    void withNoSyncedOrAccountGroupsStaleAccountGroupMembersAreStillRemoved() {
        when(mapper.listSyncedGroups()).thenReturn(List.of());
        when(mapper.listAccountGroups()).thenReturn(List.of());
        task.run();
        verify(mapper).removeUnusedAccountGroups();
    }

    @Test
    void failureDoesNotPublishOrPruneSnapshot() {
        when(lp.getUserManager().loadUser(id))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")));
        task.run();
        verify(mapper, never()).refreshLuckpermsMember(anyInt(), any(), anyString());
        verify(mapper, never()).removeLuckpermsMember(anyInt(), any());
        verify(mapper, never()).refreshAccountGroupMember(anyString(), any());
        verify(mapper, never()).removeAccountGroupMember(anyString(), any());
    }

    @Test
    void selfSyncUsesTheSameRelationshipResolution() {
        Group group = mock(Group.class);
        when(group.getName()).thenReturn("staff");
        when(user.getInheritedGroups(options)).thenReturn(List.of(group));
        task.reconcilePlayer(id);
        verify(mapper).refreshLuckpermsMember(1, id, "group.staff");
        verify(mapper).refreshAccountGroupMember("staff", id);
        when(user.getInheritedGroups(options)).thenReturn(List.of());
        task.reconcilePlayer(id);
        verify(mapper).removeLuckpermsMember(1, id);
        verify(mapper).removeAccountGroupMember("staff", id);
    }

    @Test
    void resolvesGroupsOncePerUserAndRefreshesOnNextRun() {
        Group staffGroup = mock(Group.class);
        when(staffGroup.getName()).thenReturn("STAFF");
        when(user.getInheritedGroups(options)).thenReturn(List.of(staffGroup));
        when(mapper.listAccountGroups()).thenReturn(List.of("staff", "admin", "finance"));

        task.run();

        verify(user, times(1)).getInheritedGroups(options);
        verify(mapper).refreshLuckpermsMember(1, id, "group.staff");
        verify(mapper).refreshAccountGroupMember("staff", id);
        verify(mapper, never()).refreshAccountGroupMember(eq("admin"), any());
        verify(user, never()).getCachedData();

        when(user.getInheritedGroups(options)).thenReturn(List.of());
        when(mapper.listLuckpermsMemberUuids(1)).thenReturn(List.of(id));
        when(mapper.listAccountGroupMembers("staff")).thenReturn(List.of(id));
        task.run();

        verify(user, times(2)).getInheritedGroups(options);
        verify(mapper).removeLuckpermsMember(1, id);
        verify(mapper).removeAccountGroupMember("staff", id);
    }

    @Test
    void selfSyncReusesResolutionButDoesNotShareItBetweenPlayers() {
        Group staffGroup = mock(Group.class);
        when(staffGroup.getName()).thenReturn("staff");
        when(user.getInheritedGroups(options)).thenReturn(List.of(staffGroup));
        task.reconcilePlayer(id);
        verify(user, times(1)).getInheritedGroups(options);
        verify(mapper).refreshAccountGroupMember("staff", id);

        UUID otherId = UUID.randomUUID();
        User other = mock(User.class);
        when(lp.getUserManager().loadUser(otherId)).thenReturn(CompletableFuture.completedFuture(other));
        when(other.getInheritedGroups(options)).thenReturn(List.of());
        task.reconcilePlayer(otherId);
        verify(other, times(1)).getInheritedGroups(options);
        verify(mapper).removeAccountGroupMember("staff", otherId);
        verify(mapper, never()).refreshAccountGroupMember("staff", otherId);
    }

    @Test
    void permissionBindingsReusePermissionDataAndKeepEffectiveDenials() {
        SyncedGroup allowed = new SyncedGroup();
        allowed.setGroupId(2);
        allowed.setLuckpermsNode(" Treasury.Read ");
        SyncedGroup denied = new SyncedGroup();
        denied.setGroupId(3);
        denied.setLuckpermsNode("treasury.write");
        when(mapper.listSyncedGroups()).thenReturn(List.of(allowed, denied));
        when(mapper.listAccountGroups()).thenReturn(List.of());
        var cachedData = user.getCachedData();
        var permissions = cachedData.getPermissionData(options);
        when(permissions.checkPermission("treasury.read")).thenReturn(Tristate.TRUE);
        when(permissions.checkPermission("treasury.write")).thenReturn(Tristate.FALSE);
        clearInvocations(user, cachedData);

        task.reconcilePlayer(id);

        verify(cachedData, times(1)).getPermissionData(options);
        verify(user, never()).getInheritedGroups(any());
        verify(mapper).refreshLuckpermsMember(2, id, " Treasury.Read ");
        verify(mapper).removeLuckpermsMember(3, id);
        verify(mapper, never()).refreshLuckpermsMember(eq(3), any(), anyString());
    }

    @Test
    void onlyHoldersOfRelevantNodesAreLoaded() {
        Group staff = mock(Group.class);
        when(staff.getName()).thenReturn("staff");
        Group owner = mock(Group.class);
        when(owner.getName()).thenReturn("owner");
        InheritanceNode inheritsStaff = mock(InheritanceNode.class);
        when(inheritsStaff.getGroupName()).thenReturn("staff");
        when(owner.getNodes(NodeType.INHERITANCE)).thenReturn(List.of(inheritsStaff));
        when(lp.getGroupManager().getLoadedGroups()).thenReturn(Set.of(staff, owner));
        NodeMatcherFactory factory = lp.getNodeMatcherFactory();
        List<String> searched = new ArrayList<>();
        when(factory.key(anyString())).thenAnswer(inv -> {
            searched.add(inv.getArgument(0));
            return mock(NodeMatcher.class);
        });
        UUID stranger = UUID.randomUUID();
        when(mapper.listLuckpermsMemberUuids(1)).thenReturn(List.of(stranger));
        when(user.getInheritedGroups(options)).thenReturn(List.of(staff));

        task.run();

        assertEquals(Set.of("group.staff", "group.owner"), Set.copyOf(searched));
        verify(lp.getUserManager(), never()).getUniqueUsers();
        verify(lp.getUserManager(), never()).loadUser(stranger);
        verify(mapper).refreshLuckpermsMember(1, id, "group.staff");
        // A former member no search returns is revoked without being loaded.
        verify(mapper).removeLuckpermsMember(1, stranger);
    }

    @Test
    void permissionTableIsNotBuiltForUsersHoldingNothingThatCouldGrantIt() {
        usePermissionRule("treasury.group.administrator");
        when(mapper.listLuckpermsMemberUuids(4)).thenReturn(List.of(id));
        when(plugin.getServer().getPluginManager().getPermissions()).thenReturn(Set.of());
        Node unrelated = mock(Node.class);
        when(unrelated.getKey()).thenReturn("essentials.home");
        when(user.getNodes()).thenReturn(List.of(unrelated));
        when(user.getInheritedGroups(options)).thenReturn(List.of());

        task.run();

        verify(user, never()).getCachedData();
        verify(mapper).removeLuckpermsMember(4, id);
        verify(mapper, never()).refreshLuckpermsMember(eq(4), any(), anyString());
    }

    @Test
    void holderOfAGrantingWildcardIsResolvedExactly() {
        usePermissionRule("treasury.group.administrator");
        when(plugin.getServer().getPluginManager().getPermissions()).thenReturn(Set.of());
        Node wildcard = mock(Node.class);
        when(wildcard.getKey()).thenReturn("treasury.*");
        when(user.getNodes()).thenReturn(List.of(wildcard));
        when(user.getCachedData().getPermissionData(options).checkPermission("treasury.group.administrator"))
                .thenReturn(Tristate.TRUE);

        task.run();

        verify(mapper).refreshLuckpermsMember(4, id, "treasury.group.administrator");
    }

    @Test
    void ruleGrantedByABukkitDefaultFallsBackToEveryStoredUser() {
        usePermissionRule("treasury.view");
        when(plugin.getServer().getPluginManager().getPermissions())
                .thenReturn(Set.of(new Permission("treasury.view", PermissionDefault.TRUE)));
        when(user.getCachedData().getPermissionData(options).checkPermission("treasury.view"))
                .thenReturn(Tristate.TRUE);

        task.run();

        verify(lp.getUserManager()).getUniqueUsers();
        verify(lp.getUserManager(), never()).searchAll(any());
        verify(mapper).refreshLuckpermsMember(4, id, "treasury.view");
    }

    @Test
    void ownNodesAreReadOncePerUserAcrossPermissionRules() {
        SyncedGroup first = new SyncedGroup();
        first.setGroupId(5);
        first.setLuckpermsNode("treasury.group.administrator");
        SyncedGroup second = new SyncedGroup();
        second.setGroupId(6);
        second.setLuckpermsNode("treasury.group.moderator");
        when(mapper.listSyncedGroups()).thenReturn(List.of(first, second));
        when(mapper.listAccountGroups()).thenReturn(List.of());
        when(plugin.getServer().getPluginManager().getPermissions()).thenReturn(Set.of());
        Node unrelated = mock(Node.class);
        when(unrelated.getKey()).thenReturn("essentials.home");
        when(user.getNodes()).thenReturn(List.of(unrelated));

        task.run();

        verify(user, times(1)).getNodes();
        verify(user, never()).getCachedData();
    }

    private void usePermissionRule(String node) {
        SyncedGroup permissionGroup = new SyncedGroup();
        permissionGroup.setGroupId(4);
        permissionGroup.setLuckpermsNode(node);
        when(mapper.listSyncedGroups()).thenReturn(List.of(permissionGroup));
        when(mapper.listAccountGroups()).thenReturn(List.of());
    }
}
