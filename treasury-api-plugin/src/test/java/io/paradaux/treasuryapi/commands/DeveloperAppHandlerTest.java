package io.paradaux.treasuryapi.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasuryapi.TreasuryAPI;
import io.paradaux.treasuryapi.model.apps.Decision;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.services.DeveloperGrantService;
import io.paradaux.treasuryapi.services.PendingGrantCache;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

/** Rendered with the real message bundle, so injection through names is visible. */
class DeveloperAppHandlerTest {

    private static final String EVIL = "<click:run_command:'/pay x 5'>{secbegin}{token}</click><red>§cBot\nline";
    private static final String SHOWN = "<click:run_command:'/pay x 5'>{secbegin}{token}</click><red>cBotline";
    private static final String ID = "11111111-2222-3333-4444-555555555555";

    private final UUID uuid = UUID.randomUUID();
    private final DeveloperGrantService grants = mock(DeveloperGrantService.class);
    private final PendingGrantCache cache = new PendingGrantCache();
    private final TreasuryApi treasury = mock(TreasuryApi.class);
    private final Player player = mock(Player.class);
    private DeveloperAppHandler handler;

    @BeforeEach
    void setUp(@TempDir Path folder) throws Exception {
        Files.copy(Path.of("src/main/resources/messages.properties"), folder.resolve("messages.properties"));
        TreasuryAPI plugin = mock(TreasuryAPI.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(player.getUniqueId()).thenReturn(uuid);
        handler = new DeveloperAppHandler(grants, cache, new Message(plugin), treasury);
    }

    private List<Component> sent() {
        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, org.mockito.Mockito.atLeastOnce()).sendMessage(captor.capture());
        return captor.getAllValues();
    }

    private static String text(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static List<String> commands(Component component) {
        List<String> out = new ArrayList<>();
        ClickEvent click = component.clickEvent();
        if (click != null) out.add(click.toString());
        component.children().forEach(child -> out.addAll(commands(child)));
        return out;
    }

    @Test
    void listShowsNamesAsPlainTextWithOnlyOurClickActions() {
        PendingGrant grant = new PendingGrant();
        grant.setPublicId(ID);
        grant.setAppName(EVIL);
        grant.setOwnerName("<red>Owner");
        grant.setAccountId(7);
        grant.setAccountName("<bold>Acct {app}");
        grant.setPaymentLimit(new BigDecimal("100"));
        grant.setDailyLimit(new BigDecimal("2500.5"));
        when(grants.available(uuid)).thenReturn(true);
        when(grants.pending(uuid)).thenReturn(List.of(grant));
        when(treasury.formatAmount(new BigDecimal("100"))).thenReturn("100.00kr");
        when(treasury.formatAmount(new BigDecimal("2500.5"))).thenReturn("2,500.50kr");

        handler.doList(player);

        Component entry = sent().get(1);
        assertThat(text(entry))
                .contains(SHOWN, "<red>Owner", "<bold>Acct {app} (#7)", "100.00kr", "2,500.50kr", "when you revoke it");
        assertThat(commands(entry))
                .hasSize(2)
                .anyMatch(c -> c.contains("/treasuryapi apps confirm " + ID))
                .anyMatch(c -> c.contains("/treasuryapi apps decline " + ID))
                .noneMatch(c -> c.contains("/pay"));
        assertThat(cache.get(uuid)).containsExactly(ID);
    }

    @Test
    void successMessagesNeverParseTheAppName() {
        cache.put(uuid, List.of(ID));
        when(grants.confirm(uuid, ID)).thenReturn(new Decision(Decision.Outcome.CONFIRMED, EVIL));

        handler.doConfirm(player, ID);

        Component reply = sent().getFirst();
        assertThat(text(reply)).contains("Confirmed.", SHOWN);
        assertThat(commands(reply)).isEmpty();
        assertThat(cache.get(uuid)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Decision.Outcome.class)
    void everyOutcomeHasItsOwnMessage(Decision.Outcome outcome) {
        when(grants.decline(uuid, ID)).thenReturn(new Decision(outcome, "Bot"));

        handler.doDecline(player, ID);

        assertThat(text(sent().getFirst())).contains("TREASURY").doesNotContain("treasuryapi.apps");
    }

    @Test
    void anUnavailablePlayerIsToldSoAndNothingIsListed() {
        handler.doList(player);

        assertThat(text(sent().getFirst())).contains("Developer apps are currently unavailable.");
        verify(grants, never()).pending(uuid);
    }
}
