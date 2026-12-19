package io.paradaux.treasuryapi.tasks;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.matcher.NodeMatcher;
import net.luckperms.api.node.matcher.NodeMatcherFactory;
import org.bukkit.permissions.Permission;

/**
 * Works out which LuckPerms users could possibly satisfy each Explorer rule, so a
 * reconciliation run loads and resolves those users only, not every user LP has seen
 * (PAR-608). The result over-approximates; LuckPerms still gives the exact answer for
 * each candidate, so negations, contexts and expiry behave exactly as before.
 *
 * <p>A permission rule {@code K} can only be granted by one of the processors that
 * LuckPerms on Bukkit runs:
 * <ul>
 *   <li>direct: a node whose key is {@code K};
 *   <li>wildcard: {@code a.*}, {@code a.b.*}, {@code *} or {@code '*'};
 *   <li>Sponge implicit wildcard: {@code a} or {@code a.b} (off by default; included anyway);
 *   <li>Bukkit child permissions: a registered permission whose children include {@code K};
 *   <li>regex ({@code r=...}) and shorthand ({@code a.(b|c)}) nodes, which are not
 *       evaluated here: any holder counts as a candidate;
 *   <li>Bukkit defaults, which grant to everyone. A rule a default can grant cannot be
 *       narrowed, so the run falls back to every stored user.
 * </ul>
 * Each of these can be held directly or through any group that inherits a group
 * holding it.
 */
final class MembershipCandidates {
    private static final String GROUP_PREFIX = "group.";

    /** Rule → lower-case names of groups whose members may satisfy it. */
    private final Map<String, Set<String>> holderGroups = new HashMap<>();
    /** Permission rule → node keys that may grant it, compared case-insensitively. */
    private final Map<String, Set<String>> grantingKeys = new HashMap<>();
    /** Permission rules that a Bukkit default grants without any stored node. */
    private final Set<String> unbounded = new LinkedHashSet<>();

    private MembershipCandidates() {}

    /**
     * @param rules normalised rule keys ({@code group.x} or a permission)
     * @param groups every loaded LP group
     * @param bukkitPermissions every registered Bukkit permission; only read when a
     *     permission rule exists
     */
    static MembershipCandidates analyse(
            Collection<String> rules,
            Collection<? extends Group> groups,
            Supplier<? extends Collection<Permission>> bukkitPermissions) {
        MembershipCandidates result = new MembershipCandidates();
        Map<String, List<String>> heirs = heirsByGroup(groups);
        Map<String, List<Permission>> parents = null;
        for (String rule : rules) {
            if (rule.startsWith(GROUP_PREFIX)) {
                result.holderGroups.put(rule, closure(Set.of(rule.substring(GROUP_PREFIX.length())), heirs));
                continue;
            }
            if (parents == null) parents = parentsByChild(bukkitPermissions.get());
            result.grantingKeys.put(rule, grantingKeys(rule, parents));
            if (grantedByDefault(rule, parents)) result.unbounded.add(rule);
        }
        if (result.grantingKeys.isEmpty()) return result;
        // getNodes() copies the group's node list, so read each group once for every rule.
        Map<String, Set<String>> roots = new HashMap<>();
        for (Group group : groups) {
            Collection<Node> nodes = group.getNodes();
            for (var entry : result.grantingKeys.entrySet()) {
                for (Node node : nodes) {
                    if (mayGrant(node, entry.getValue())) {
                        roots.computeIfAbsent(entry.getKey(), k -> new HashSet<>())
                                .add(group.getName().toLowerCase(Locale.ROOT));
                        break;
                    }
                }
            }
        }
        for (String rule : result.grantingKeys.keySet()) {
            result.holderGroups.put(rule, closure(roots.getOrDefault(rule, Set.of()), heirs));
        }
        return result;
    }

    /** Rules that must be resolved for every stored user, because a Bukkit default grants them. */
    Set<String> unboundedRules() {
        return unbounded;
    }

    /** Storage searches that, together, return every user who could satisfy a bounded rule. */
    List<NodeMatcher<?>> userSearches(NodeMatcherFactory factory) {
        Set<String> exactKeys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> prefixes = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Set<String> groupsForRule : holderGroups.values()) {
            for (String group : groupsForRule) exactKeys.add(GROUP_PREFIX + group);
        }
        for (var entry : grantingKeys.entrySet()) {
            String rule = entry.getKey();
            // One prefix search covers the rule itself, every wildcard and implicit parent
            // under its first segment, and shorthand anywhere after that segment's start.
            String root = rule.substring(0, rule.indexOf('.'));
            prefixes.add(root);
            for (String key : entry.getValue()) {
                if (!startsWithIgnoreCase(key, root)) exactKeys.add(key);
            }
        }
        List<NodeMatcher<?>> searches = new ArrayList<>(exactKeys.size() + prefixes.size() + 1);
        for (String prefix : prefixes) searches.add(factory.keyStartsWith(prefix));
        for (String key : exactKeys) {
            if (!coveredByPrefix(key, prefixes)) searches.add(factory.key(key));
        }
        if (!grantingKeys.isEmpty()) searches.add(factory.type(NodeType.REGEX_PERMISSION));
        return searches;
    }

    /**
     * Cheap check before building {@code user}'s full permission table. False means no
     * node the user holds, directly or through a group, could grant {@code rule}.
     *
     * @param inheritedGroups lower-case names of every group the user inherits
     * @param ownNodes the user's own nodes, read only if no inherited group decides it
     */
    boolean mayGrant(String rule, Set<String> inheritedGroups, Supplier<? extends Collection<Node>> ownNodes) {
        if (unbounded.contains(rule)) return true;
        Set<String> holders = holderGroups.get(rule);
        if (holders != null) {
            for (String group : inheritedGroups) {
                if (holders.contains(group)) return true;
            }
        }
        Set<String> keys = grantingKeys.get(rule);
        if (keys == null) return false;
        for (Node node : ownNodes.get()) {
            if (mayGrant(node, keys)) return true;
        }
        return false;
    }

    private static boolean mayGrant(Node node, Set<String> keys) {
        if (NodeType.REGEX_PERMISSION.equals(node.getType())) return true;
        String key = node.getKey();
        return keys.contains(key) || key.indexOf('(') >= 0;
    }

    /** {@code K}, its wildcard and implicit parents, and the Bukkit permissions whose children include any of them. */
    static Set<String> grantingKeys(String rule, Map<String, List<Permission>> parents) {
        Set<String> keys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        keys.add(rule);
        keys.add("*");
        keys.add("'*'");
        for (int dot = rule.indexOf('.'); dot >= 0; dot = rule.indexOf('.', dot + 1)) {
            String parent = rule.substring(0, dot);
            keys.add(parent);
            keys.add(parent + ".*");
        }
        ArrayDeque<String> pending = new ArrayDeque<>(keys);
        while (!pending.isEmpty()) {
            for (Permission permission : parents.getOrDefault(pending.pop().toLowerCase(Locale.ROOT), List.of())) {
                if (keys.add(permission.getName())) pending.push(permission.getName());
            }
        }
        return keys;
    }

    /** Whether Bukkit would grant {@code rule} to a non-op user who holds no node at all. */
    static boolean grantedByDefault(String rule, Map<String, List<Permission>> parents) {
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.push(rule.toLowerCase(Locale.ROOT));
        while (!pending.isEmpty()) {
            String key = pending.pop();
            if (!seen.add(key)) continue;
            for (Permission parent : parents.getOrDefault(key, List.of())) {
                if (parent.getDefault().getValue(false)) return true;
                pending.push(parent.getName().toLowerCase(Locale.ROOT));
            }
        }
        return false;
    }

    /** Child permission (lower case) → registered permissions listing it as a child; a permission is its own parent. */
    static Map<String, List<Permission>> parentsByChild(Collection<Permission> permissions) {
        Map<String, List<Permission>> parents = new HashMap<>();
        for (Permission permission : permissions) {
            parents.computeIfAbsent(permission.getName().toLowerCase(Locale.ROOT), k -> new ArrayList<>(1))
                    .add(permission);
        }
        for (Permission permission : permissions) {
            for (String child : permission.getChildren().keySet()) {
                parents.computeIfAbsent(child.toLowerCase(Locale.ROOT), k -> new ArrayList<>(1))
                        .add(permission);
            }
        }
        return parents;
    }

    /** Parent group (lower case) → groups that inherit it directly, in any context. */
    private static Map<String, List<String>> heirsByGroup(Collection<? extends Group> groups) {
        Map<String, List<String>> heirs = new HashMap<>();
        for (Group group : groups) {
            String name = group.getName().toLowerCase(Locale.ROOT);
            for (var parent : group.getNodes(NodeType.INHERITANCE)) {
                heirs.computeIfAbsent(parent.getGroupName().toLowerCase(Locale.ROOT), k -> new ArrayList<>(2))
                        .add(name);
            }
        }
        return heirs;
    }

    private static Set<String> closure(Set<String> roots, Map<String, List<String>> heirs) {
        Set<String> result = new HashSet<>(roots);
        ArrayDeque<String> pending = new ArrayDeque<>(roots);
        while (!pending.isEmpty()) {
            for (String heir : heirs.getOrDefault(pending.pop(), List.of())) {
                if (result.add(heir)) pending.push(heir);
            }
        }
        return result;
    }

    private static boolean coveredByPrefix(String key, Set<String> prefixes) {
        for (String prefix : prefixes) {
            if (startsWithIgnoreCase(key, prefix)) return true;
        }
        return false;
    }

    private static boolean startsWithIgnoreCase(String value, String prefix) {
        return value.regionMatches(true, 0, prefix, 0, prefix.length());
    }
}
