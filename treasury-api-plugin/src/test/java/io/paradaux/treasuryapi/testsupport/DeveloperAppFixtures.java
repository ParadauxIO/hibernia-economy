package io.paradaux.treasuryapi.testsupport;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Rows for developer app tests. The seeded world: {@link #developer} is linked and owns
 * app 1, approved as "Shop Bot"; {@link #player} owns personal account 10; {@link #owner}
 * is proprietor of firm 1, whose account is 20.
 */
public final class DeveloperAppFixtures {

    public final UUID developer = UUID.randomUUID();
    public final UUID player = UUID.randomUUID();
    public final UUID owner = UUID.randomUUID();
    private final DataSource dataSource;

    public DeveloperAppFixtures(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public DeveloperAppFixtures seed() {
        named(developer, "Devon");
        named(player, "Paula");
        named(owner, "Owen");
        identity(developer);
        execute("INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name) VALUES "
                + "(10, 'PERSONAL', " + bin(player) + ", 'Paula')");
        execute("INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin) VALUES (1, 'Acme', " + bin(owner) + ")");
        execute("INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name) VALUES "
                + "(20, 'BUSINESS', " + bin(owner) + ", 'Acme Main')");
        execute("INSERT INTO firm_accounts (firm_id, account_id) VALUES (1, 20)");
        execute("INSERT INTO developer_app (app_id, public_id, responsible_uuid_bin) VALUES "
                + "(1, '00000000-0000-0000-0000-0000000000a1', " + bin(developer) + ")");
        version(1, 1, "Shop Bot", "APPROVED");
        execute("UPDATE developer_app SET live_version_id = 1 WHERE app_id = 1");
        return this;
    }

    public void version(long versionId, long appId, String name, String state) {
        execute("INSERT INTO developer_app_version (version_id, app_id, state, name, description, permissions, "
                + "permission_reason, support_contact, discord_handle, backup_contact, hosting_provider) VALUES ("
                + versionId + ", " + appId + ", '" + state + "', '"
                + name.replace("\\", "\\\\").replace("'", "''")
                + "', 'd', 'payments.create', 'r', 's', 'h', 'b', 'p')");
    }

    /** A pending payment grant on app 1; returns its public id. */
    public String grant(UUID approver, int accountId, Integer firmId) {
        String publicId = UUID.randomUUID().toString();
        execute("INSERT INTO developer_app_grant (public_id, app_id, account_id, firm_id, approver_uuid_bin, "
                + "permissions, payment_limit, daily_limit, status, customer_ref) VALUES ('" + publicId + "', 1, "
                + accountId + ", " + firmId + ", " + bin(approver)
                + ", 'balance.read,payments.create', 100, 2500.5, 'PENDING', 'cust-7')");
        return publicId;
    }

    public void named(UUID uuid, String name) {
        execute("INSERT INTO economy_players (player_uuid_bin, current_name) VALUES (" + bin(uuid) + ", '" + name
                + "')");
    }

    public void identity(UUID uuid) {
        execute("INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin) VALUES ('" + uuid + "', " + bin(uuid)
                + ")");
    }

    public void preview(UUID uuid) {
        execute("INSERT INTO explorer_role (player_uuid_bin, role) VALUES (" + bin(uuid) + ", 'admin')");
    }

    public void previewThroughGroup(UUID uuid, String source) {
        execute("INSERT IGNORE INTO explorer_group (group_id, name) VALUES (5, 'Testers')");
        execute("INSERT IGNORE INTO explorer_group_capability (group_id, capability) VALUES (5, 'admin')");
        execute("INSERT INTO explorer_group_member (group_id, player_uuid_bin, source) VALUES (5, " + bin(uuid) + ", '"
                + source + "')");
    }

    public String status(String grantId) {
        return strings("SELECT status FROM developer_app_grant WHERE public_id = '" + grantId + "'")
                .getFirst();
    }

    public static String bin(UUID uuid) {
        return "uuid_to_bin('" + uuid + "')";
    }

    public void execute(String sql) {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }

    /** The first column of every row. */
    public List<String> strings(String sql) {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement();
                var r = s.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (r.next()) out.add(r.getString(1));
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }
}
