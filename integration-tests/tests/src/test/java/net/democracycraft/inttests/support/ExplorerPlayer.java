package net.democracycraft.inttests.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.paradaux.mockclient.MockPlayer;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Real players for the Explorer browser specs, which cannot speak Minecraft themselves.
 *
 * <pre>
 * join &lt;file&gt; &lt;role&gt;=&lt;prefix&gt;...   first join for each role; writes their names, ids and accounts
 * run &lt;name&gt; &lt;ready&gt; &lt;reply&gt; &lt;command&gt;  the player rejoins, waits for the server's line saying
 *                                   they may (permissions attach after join), runs the
 *                                   command and waits for the reply
 * </pre>
 */
public final class ExplorerPlayer {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "join" -> join(Path.of(args[1]), List.of(args).subList(2, args.length));
            case "run" -> run(args[1], args[2], args[3], args[4]);
            default -> throw new IllegalArgumentException("Unknown mode " + args[0]);
        }
    }

    private static void join(Path file, List<String> roles) throws Exception {
        Map<String, Object> players = new LinkedHashMap<>();
        List<MockPlayer> online = new ArrayList<>();
        try {
            for (String role : roles) {
                String[] parts = role.split("=", 2);
                MockPlayer player = MockPlayer.connectLocal(Usernames.fresh(parts[1]));
                online.add(player);
                Ledger.waitForPersonalBalance(player.getUuid(), TIMEOUT);
                players.put(parts[0], Map.of(
                        "uuid", player.getUuid().toString(),
                        "name", player.getUsername(),
                        "account", Ledger.personalAccountId(player.getUuid()).orElseThrow()));
            }
        } finally {
            online.forEach(MockPlayer::close);
        }
        new ObjectMapper().writeValue(file.toFile(), players);
    }

    private static void run(String name, String ready, String reply, String command) throws Exception {
        try (MockPlayer player = MockPlayer.connectLocal(name)) {
            player.awaitMessageContaining(ready, TIMEOUT);
            player.chatCommand(command);
            player.awaitMessageContaining(reply, TIMEOUT);
        }
    }

    private ExplorerPlayer() {}
}
