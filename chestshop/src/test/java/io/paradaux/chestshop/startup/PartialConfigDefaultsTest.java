package io.paradaux.chestshop.startup;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.inject.Guice;
import io.paradaux.chestshop.ChestShop;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.hibernia.framework.configurator.ConfigurationLoader;
import io.paradaux.hibernia.framework.guice.HiberniaModule;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;

/** A config.yml that holds only some keys takes the bundled config.yml value for every other key. */
class PartialConfigDefaultsTest {
    private ServerMock server;
    private ChestShop plugin;

    @BeforeEach
    void boot() {
        server = MockBukkit.mock();
        plugin = (ChestShop) server.getPluginManager().loadPlugin(ChestShop.class);
    }

    @AfterEach
    void shutdown() {
        MockBukkit.unmock();
    }

    @Test
    void keysMissingFromAnExistingFileGetTheBundledDefaults() throws Exception {
        Path folder = plugin.getDataFolder().toPath();
        Files.createDirectories(folder);
        Files.writeString(
                folder.resolve("config.yml"), "FIND_SEARCH_COOLDOWN_MILLIS: 0\nFIND_QUEUE_WAIT_MILLIS: 30000\n");

        var hibernia = HiberniaModule.forPlugin(plugin)
                .scanConfiguration("io.paradaux.chestshop.model.config")
                .build();
        var injector = Guice.createInjector(hibernia);
        var config = injector.getInstance(ConfigurationLoader.class).getComponent(ChestShopConfiguration.class);

        assertThat(config.getFindSearchCooldownMillis()).isZero();
        assertThat(config.getFindQueueWaitMillis()).isEqualTo(30_000L);
        assertThat(config.isGovernmentShopBlocked("GovernmentFines")).isTrue();
        assertThat(config.isGovernmentShopBlocked("TreasuryIngest")).isTrue();
        assertThat(config.isGovernmentShopBlocked("starting-balances")).isTrue();
        assertThat(config.getShopInteractionInterval()).isEqualTo(250);
    }
}
