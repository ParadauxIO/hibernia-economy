package io.paradaux.business.commands.resolvers;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.services.FirmPlayerNameIndex;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.hibernia.framework.commander.spi.ParameterResolver;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.command.CommandSender;

/** Resolves an {@link ExactFirmPlayer}: a UUID or an exact case-insensitive name only. */
@Singleton
public final class ExactFirmPlayerResolver implements ParameterResolver<ExactFirmPlayer> {

    private final FirmPlayerService players;
    private final FirmPlayerNameIndex nameIndex;

    @Inject
    public ExactFirmPlayerResolver(FirmPlayerService players, FirmPlayerNameIndex nameIndex) {
        this.players = players;
        this.nameIndex = nameIndex;
    }

    @Override
    public Class<ExactFirmPlayer> type() {
        return ExactFirmPlayer.class;
    }

    @Override
    public Optional<ExactFirmPlayer> resolve(String token, CommandSender sender) {
        if (token == null || token.isBlank()) return Optional.empty();

        UUID asUuid = tryParseUuid(token);
        Optional<FirmPlayer> found = asUuid != null ? players.findByUuid(asUuid) : players.findByName(token);
        return found.map(ExactFirmPlayer::new);
    }

    @Override
    public List<String> suggestions(String prefix, CommandSender sender) {
        String p = (prefix == null) ? "" : prefix.trim();
        return nameIndex.suggest(p, 20);
    }

    private static UUID tryParseUuid(String s) {
        try {
            String norm = s.trim();
            if (norm.length() == 32) {
                norm = norm.substring(0, 8) + "-" + norm.substring(8, 12) + "-" + norm.substring(12, 16) + "-"
                        + norm.substring(16, 20) + "-" + norm.substring(20);
            }
            return UUID.fromString(norm.toLowerCase(Locale.ROOT));
        } catch (Exception ignored) {
            return null;
        }
    }
}
