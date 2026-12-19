package io.paradaux.treasuryapi.tasks;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.matcher.NodeMatcher;
import net.luckperms.api.node.matcher.NodeMatcherFactory;
import net.luckperms.api.node.types.InheritanceNode;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.junit.jupiter.api.Test;

class MembershipCandidatesTest {
    private static final String RULE = "treasury.group.administrator";

    @Test
    void grantingKeysCoverDirectWildcardImplicitAndBukkitParents() {
        var grandparent = new Permission("staff.all", PermissionDefault.OP, Map.of("treasury.admin", true));
        var parent = new Permission("treasury.admin", PermissionDefault.OP, Map.of(RULE, true));
        var unrelated = new Permission("essentials.home", PermissionDefault.TRUE);
        var parents = MembershipCandidates.parentsByChild(List.of(grandparent, parent, unrelated));

        Set<String> keys = MembershipCandidates.grantingKeys(RULE, parents);

        for (String expected : List.of(
                RULE,
                "TREASURY.GROUP.ADMINISTRATOR",
                "treasury.group.*",
                "treasury.*",
                "treasury.group",
                "treasury",
                "*",
                "'*'",
                "treasury.admin",
                "staff.all")) {
            assertTrue(keys.contains(expected), expected);
        }
        assertFalse(keys.contains("essentials.home"));
        assertFalse(keys.contains("treasury.group.administrator.*"));
        assertFalse(keys.contains("treasury.group.moderator"));
    }

    @Test
    void onlyNonOpDefaultsMakeARuleUnbounded() {
        var opOnly = new Permission(RULE, PermissionDefault.OP);
        assertFalse(MembershipCandidates.grantedByDefault(RULE, MembershipCandidates.parentsByChild(List.of(opOnly))));

        var everyone = new Permission("treasury.basic", PermissionDefault.TRUE, Map.of(RULE, true));
        assertTrue(MembershipCandidates.grantedByDefault(RULE, MembershipCandidates.parentsByChild(List.of(everyone))));

        var notOp = new Permission(RULE, PermissionDefault.NOT_OP);
        assertTrue(MembershipCandidates.grantedByDefault(RULE, MembershipCandidates.parentsByChild(List.of(notOp))));

        // A default on a mere wildcard does not reach K: Bukkit defaults grant declared children only.
        var wildcard = new Permission("treasury.*", PermissionDefault.TRUE);
        assertFalse(
                MembershipCandidates.grantedByDefault(RULE, MembershipCandidates.parentsByChild(List.of(wildcard))));
    }

    @Test
    void holderGroupsFollowInheritanceToEveryHeir() {
        Group admin = group("admin", List.of(node("*")));
        Group owner = group("owner", List.of(), "admin");
        Group founder = group("founder", List.of(), "owner");
        Group moderator = group("moderator", List.of(node("treasury.group.moderator")));
        Group helper = group("helper", List.of(), "moderator");

        var candidates = MembershipCandidates.analyse(
                List.of(RULE, "group.moderator"), List.of(admin, owner, founder, moderator, helper), List::of);
        List<String> searched = searches(candidates);

        assertTrue(searched.containsAll(List.of(
                "key:group.admin",
                "key:group.owner",
                "key:group.founder",
                "key:group.moderator",
                "key:group.helper",
                "prefix:treasury",
                "key:*",
                "key:'*'",
                "type:REGEX_PERMISSION")));
        // Covered by the prefix search, so not searched again.
        assertFalse(searched.contains("key:" + RULE));
        assertFalse(searched.contains("key:treasury.*"));
        assertEquals(searched.size(), Set.copyOf(searched).size());
    }

    @Test
    void groupOnlyRulesNeverSearchPermissionNodes() {
        Group staff = group("staff", List.of(node("*")));
        var candidates = MembershipCandidates.analyse(List.of("group.staff"), List.of(staff), () -> {
            throw new AssertionError("Bukkit permissions read for a group-only run");
        });
        assertEquals(List.of("key:group.staff"), searches(candidates));
    }

    @Test
    void regexAndShorthandHoldersAreCandidates() {
        Group regex = group("regex", List.of(regexNode()));
        Group shorthand = group("shorthand", List.of(node("treasury.group.(administrator|moderator)")));
        Group plain = group("plain", List.of(node("essentials.home")));

        var candidates = MembershipCandidates.analyse(List.of(RULE), List.of(regex, shorthand, plain), List::of);
        List<String> searched = searches(candidates);

        assertTrue(searched.contains("key:group.regex"));
        assertTrue(searched.contains("key:group.shorthand"));
        assertFalse(searched.contains("key:group.plain"));
    }

    @Test
    void preCheckOnlyPassesUsersWhoHoldAGrantingNode() {
        Group admin = group("admin", List.of(node("treasury.*")));
        var candidates = MembershipCandidates.analyse(List.of(RULE), List.of(admin), List::of);

        User viaGroup = user(List.of(node("essentials.home")));
        assertTrue(candidates.mayGrant(RULE, Set.of("default", "admin"), viaGroup::getNodes));
        verify(viaGroup, never()).getNodes();

        User viaOwnNode = user(List.of(node("Treasury.Group.Administrator")));
        assertTrue(candidates.mayGrant(RULE, Set.of("default"), viaOwnNode::getNodes));

        User viaRegex = user(List.of(regexNode()));
        assertTrue(candidates.mayGrant(RULE, Set.of("default"), viaRegex::getNodes));

        User nobody = user(List.of(node("essentials.home"), node("treasury.group.moderator")));
        assertFalse(candidates.mayGrant(RULE, Set.of("default"), nobody::getNodes));
        assertTrue(candidates.unboundedRules().isEmpty());
    }

    @Test
    void bukkitDefaultMarksRuleUnboundedAndPreCheckAlwaysPasses() {
        var candidates = MembershipCandidates.analyse(
                List.of(RULE), List.of(), () -> List.of(new Permission(RULE, PermissionDefault.TRUE)));
        assertEquals(Set.of(RULE), candidates.unboundedRules());
        assertTrue(candidates.mayGrant(RULE, Set.of(), List::of));
    }

    @Test
    void eachGroupNodeListIsCopiedOncePerRunWhateverTheRuleCount() {
        Group admin = group("admin", List.of(node("essentials.home")));
        MembershipCandidates.analyse(
                List.of(RULE, "treasury.group.moderator", "treasury.group.doc", "group.admin"),
                List.of(admin),
                List::of);
        verify(admin, times(1)).getNodes();
    }

    private static List<String> searches(MembershipCandidates candidates) {
        NodeMatcherFactory factory = mock(NodeMatcherFactory.class);
        List<String> out = new ArrayList<>();
        when(factory.key(anyString())).thenAnswer(inv -> recorded(out, "key:" + inv.getArgument(0)));
        when(factory.keyStartsWith(anyString())).thenAnswer(inv -> recorded(out, "prefix:" + inv.getArgument(0)));
        when(factory.type(any()))
                .thenAnswer(inv ->
                        recorded(out, "type:" + inv.<NodeType<?>>getArgument(0).name()));
        candidates.userSearches(factory);
        return out;
    }

    private static NodeMatcher<?> recorded(List<String> out, String description) {
        out.add(description);
        return mock(NodeMatcher.class);
    }

    private static Group group(String name, List<Node> nodes, String... parents) {
        Group group = mock(Group.class);
        when(group.getName()).thenReturn(name);
        when(group.getNodes()).thenReturn(nodes);
        List<InheritanceNode> inheritance = new ArrayList<>();
        for (String parent : parents) {
            InheritanceNode node = mock(InheritanceNode.class);
            when(node.getGroupName()).thenReturn(parent);
            inheritance.add(node);
        }
        when(group.getNodes(NodeType.INHERITANCE)).thenReturn(inheritance);
        return group;
    }

    private static User user(List<Node> nodes) {
        User user = mock(User.class);
        when(user.getNodes()).thenReturn(nodes);
        return user;
    }

    private static Node node(String key) {
        Node node = mock(Node.class);
        when(node.getKey()).thenReturn(key);
        return node;
    }

    private static Node regexNode() {
        Node node = mock(Node.class);
        when(node.getKey()).thenReturn("r=treasury\\..*");
        doReturn(NodeType.REGEX_PERMISSION).when(node).getType();
        return node;
    }
}
