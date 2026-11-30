package net.democracycraft.inttests.chestshop;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Dialogs;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.Menus;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Usernames;
import org.cloudburstmc.nbt.NbtMap;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundCommandSuggestionsPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundCommandSuggestionPacket;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /find} for a plain enchanted book stored under two codes. With {@code repair-cost}
 * excluded, a clean book and an anvil-merged copy trade as one item and share the readable
 * name {@code Bk Riptide III}, but each keeps its own stored code. Before the fix, tab
 * completion offered the raw codes and a search reached only the shops under one of them.
 */
class FindShorthandSearchTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    /** The finder's suggestion index refreshes every 600 ticks. */
    private static final Duration INDEX_REFRESH = Duration.ofSeconds(45);
    private static final String BOOK = "minecraft:enchanted_book[stored_enchantments={\"minecraft:riptide\":3}]";
    private static final String MERGED_BOOK =
            "minecraft:enchanted_book[stored_enchantments={\"minecraft:riptide\":3},repair_cost=1]";
    private static final Pattern SHOP_COUNT = Pattern.compile("(\\d+) shops");

    @Test
    void aBookStoredUnderTwoCodesIsSuggestedByNameAndFoundByNameOrEitherCode() {
        String before = RconClient.send("diag configget excludedItemAttributesRaw");
        String previous = before.substring(before.indexOf(" = [") + 4, before.indexOf("] cfgHash="))
                .replace(", ", ",");
        try (MockPlayer owner = MockPlayer.connectLocal(Usernames.fresh("Fsh"));
             ChestShopFixture plain = ChestShopFixture.create();
             ChestShopFixture merged = ChestShopFixture.create()) {
            String name = owner.getUsername();
            Ledger.waitForPersonalBalance(owner.getUuid(), TIMEOUT);
            Perms.grant(name, "chestshop.find");
            RconClient.send("diag warmname " + name);

            // How production got here: a merged-book shop made before repair-cost was excluded
            // keeps its own code on the sign; once excluded, new shops for the book take the
            // readable name and the plain book's code.
            RconClient.send("diag config excludedItemAttributesRaw []");
            String mergedCode = fullNameWhileHolding(owner, MERGED_BOOK);
            assertThat(mergedCode).contains("#");
            assertThat(merged.createSellShopRaw(name, name, 1, 55, mergedCode)).contains("cancelled=false");
            show(owner, merged, mergedCode);

            RconClient.send("diag config excludedItemAttributesRaw repair-cost");
            String plainCode = fullNameWhileHolding(owner, BOOK);
            assertThat(plainCode).contains("#").isNotEqualTo(mergedCode);
            assertThat(plain.createSellShopRaw(name, name, 1, 40, "bk riptide iii")).contains("cancelled=false");
            show(owner, plain, plainCode);
            assertThat(Market.shopAt("world", merged.signPos().x(), merged.signPos().y(), merged.signPos().z())
                            .orElseThrow()
                            .itemKey())
                    .as("the older shop keeps its own code")
                    .isEqualTo(mergedCode);

            Await.until("both codes indexed under Bk Riptide III",
                    () -> suggestions(owner, "/find bk ript"),
                    matches -> matches.contains("Bk Riptide III"), INDEX_REFRESH);
            assertThat(suggestions(owner, "/find Enchanted Book#"))
                    .as("codes that have a readable name are suggested by that name")
                    .doesNotContain(plainCode, mergedCode);

            assertThat(shopsFound(owner, "Bk Riptide III")).isEqualTo(2);
            assertThat(shopsFound(owner, plainCode)).isEqualTo(2);
            assertThat(shopsFound(owner, mergedCode)).isEqualTo(2);
        } finally {
            RconClient.send("diag config excludedItemAttributesRaw " + (previous.isEmpty() ? "[]" : previous));
        }
    }

    private static void show(MockPlayer owner, ChestShopFixture shop, String code) {
        shop.positionClicker(owner, owner.getUsername());
        owner.awaitMessageAfter(() -> owner.chatCommand("/cs toggle visibility true"),
                line -> line.contains("Shop is now shown"), TIMEOUT);
        Barrier.settle();
        var pos = shop.signPos();
        Market.Shop persisted = Await.until("shop at " + pos + " registered as " + code,
                () -> Market.shopAt("world", pos.x(), pos.y(), pos.z()).orElse(null),
                state -> state != null && state.visible() && code.equals(state.itemKey()), TIMEOUT);
        assertThat(persisted.itemKey()).isEqualTo(code);
    }

    /** How many shops a plain {@code /find <query>} search lists. */
    private static int shopsFound(MockPlayer player, String query) {
        NbtMap dialog = Dialogs.await(player, () -> player.chatCommand("/find " + query), d -> true);
        Menus.open(player, () -> Dialogs.click(player, dialog, "Search", Map.of("fuzzy", "false")));
        Matcher count = SHOP_COUNT.matcher(Menus.summary(player));
        assertThat(count.find()).as("results summary").isTrue();
        return Integer.parseInt(count.group(1));
    }

    private static List<String> suggestions(MockPlayer player, String typed) {
        int id = typed.hashCode() & 0x7fffffff;
        ClientboundCommandSuggestionsPacket reply = player.awaitClientboundAfter(
                () -> player.sendPacket(new ServerboundCommandSuggestionPacket(id, typed)),
                ClientboundCommandSuggestionsPacket.class,
                packet -> packet.getTransactionId() == id,
                TIMEOUT);
        return List.of(reply.getMatches());
    }

    /** The "Full Name" {@code /iteminfo} prints for the given item held in the main hand. */
    private static String fullNameWhileHolding(MockPlayer player, String item) {
        RconClient.send("item replace entity " + player.getUsername() + " weapon.mainhand with " + item);
        Barrier.settle();
        player.drainMessages();
        player.chatCommand("/iteminfo");
        String reply = player.awaitMessageContaining("Full Name:", TIMEOUT);
        return reply.substring(reply.indexOf("Full Name:") + "Full Name:".length()).strip();
    }
}
