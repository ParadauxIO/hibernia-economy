package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.paradaux.hibernia.framework.configurator.ConfigurationLoader;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.internal.model.config.*;
import io.paradaux.treasury.services.ConfigPublishService;
import java.nio.file.Files;
import java.nio.file.Path;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;

class ConfigReloadServiceImplTest {
    @TempDir
    Path directory;

    @Test
    void invalidLastConfigDoesNotPublishEarlierCandidatesOrReloadMessages() throws Exception {
        Files.writeString(directory.resolve("config.yml"), """
                salaries:
                  government-account: New
                tax:
                  source-income-tax:
                    default-rate: broken
                """);
        Treasury plugin = mock(Treasury.class);
        var previous = new YamlConfiguration();
        previous.set("salaries.government-account", "Old");
        when(plugin.getConfig()).thenReturn(previous);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        var salary = new SalaryConfiguration(plugin);
        var balance = new BalanceTaxConfiguration(plugin);
        var income = new SourceIncomeTaxConfiguration(plugin);
        var oldSalary = salary.snapshot();
        var oldBalance = balance.snapshot();
        var oldIncome = income.snapshot();
        Message message = mock(Message.class);
        ConfigPublishService publisher = mock(ConfigPublishService.class);
        var service = new ConfigReloadServiceImpl(
                plugin,
                message,
                mock(ConfigurationLoader.class),
                salary,
                balance,
                income,
                mock(LoggingConfiguration.class),
                publisher,
                mock(TaxCycleConfiguration.class));
        assertThatIllegalArgumentException()
                .isThrownBy(service::reloadAll)
                .withMessageContaining("tax.source-income-tax.default-rate");
        assertThat(salary.snapshot()).isSameAs(oldSalary);
        assertThat(balance.snapshot()).isSameAs(oldBalance);
        assertThat(income.snapshot()).isSameAs(oldIncome);
        verify(plugin, never()).reloadConfig();
        verifyNoInteractions(message, publisher);
    }

    @Test
    void malformedYamlIsRejectedBeforeTouchingLiveConfiguration() throws Exception {
        Files.writeString(directory.resolve("config.yml"), "salaries: [broken");
        Treasury plugin = mock(Treasury.class);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        var service = new ConfigReloadServiceImpl(
                plugin,
                mock(Message.class),
                mock(ConfigurationLoader.class),
                mock(SalaryConfiguration.class),
                mock(BalanceTaxConfiguration.class),
                mock(SourceIncomeTaxConfiguration.class),
                mock(LoggingConfiguration.class),
                mock(ConfigPublishService.class),
                mock(TaxCycleConfiguration.class));
        assertThatIllegalArgumentException().isThrownBy(service::reloadAll);
        verify(plugin, never()).reloadConfig();
        verify(plugin, never()).getConfig();
    }

    @Test
    void validReloadPublishesCandidatesAndRetainsInjectedFrameworkInstances() throws Exception {
        Files.writeString(directory.resolve("config.yml"), """
                salaries:
                  government-account: New
                tax:
                  balance:
                    government-account: New
                  source-income-tax:
                    government-account: New
                    default-rate: 0.2
                logging:
                  level: INFO
                """);
        Treasury plugin = mock(Treasury.class);
        var previous = new YamlConfiguration();
        previous.setDefaults(new YamlConfiguration());
        when(plugin.getConfig()).thenReturn(previous);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        doAnswer(invocation -> {
                    when(plugin.getConfig())
                            .thenReturn(YamlConfiguration.loadConfiguration(
                                    directory.resolve("config.yml").toFile()));
                    return null;
                })
                .when(plugin)
                .reloadConfig();
        var salary = new SalaryConfiguration(plugin);
        var balance = new BalanceTaxConfiguration(plugin);
        var income = new SourceIncomeTaxConfiguration(plugin);
        var logging = new LoggingConfiguration();
        var loader = mock(ConfigurationLoader.class);
        when(loader.getComponents()).thenReturn(java.util.Map.of(LoggingConfiguration.class, logging));
        Message message = mock(Message.class);
        // Publishing the docs copy is fail-open: a failed write must not fail the reload.
        ConfigPublishService publisher = mock(ConfigPublishService.class);
        doThrow(new IllegalStateException("economy_config missing"))
                .when(publisher)
                .publish();
        var service = new ConfigReloadServiceImpl(
                plugin, message, loader, salary, balance, income, logging, publisher, new TaxCycleConfiguration());
        try (var levels = mockStatic(io.paradaux.treasury.internal.utils.LoggingConfigurer.class)) {
            service.reloadAll();
            levels.verify(() -> io.paradaux.treasury.internal.utils.LoggingConfigurer.apply("INFO"));
        }
        assertThat(salary.getGovernmentAccount()).isEqualTo("New");
        assertThat(balance.getGovernmentAccount()).isEqualTo("New");
        assertThat(income.getGovernmentAccount()).isEqualTo("New");
        assertThat(logging.getLevel()).isEqualTo("INFO");
        verify(message).reload();
        verify(publisher).publish();
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> invalidSettings() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("economy:\n  format: \"#,##0.0.0\"\n", "economy.format"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "economy:\n  starting-balance: -5\n", "economy.starting-balance"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "tax:\n  cycles:\n    daily:\n      hour: 24\n", "tax.cycles.daily.hour"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "tax:\n  cycles:\n    weekly:\n      day-of-week: 8\n", "tax.cycles.weekly.day-of-week"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "tax:\n  cycles:\n    monthly:\n      day-of-month: 32\n", "tax.cycles.monthly.day-of-month"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "government:\n  fines-account: \"\"\n", "government.fines-account"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("invalidSettings")
    void invalidCoreSettingIsRefusedAndTheLiveConfigurationIsKept(String yaml, String key) throws Exception {
        Files.writeString(directory.resolve("config.yml"), yaml);
        Treasury plugin = mock(Treasury.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        var salary = new SalaryConfiguration(plugin);
        var oldSalary = salary.snapshot();
        Message message = mock(Message.class);
        ConfigPublishService publisher = mock(ConfigPublishService.class);
        var service = new ConfigReloadServiceImpl(
                plugin,
                message,
                mock(ConfigurationLoader.class),
                salary,
                new BalanceTaxConfiguration(plugin),
                new SourceIncomeTaxConfiguration(plugin),
                mock(LoggingConfiguration.class),
                publisher,
                new TaxCycleConfiguration());
        assertThatIllegalArgumentException().isThrownBy(service::reloadAll).withMessageContaining(key);
        assertThat(salary.snapshot()).isSameAs(oldSalary);
        verify(plugin, never()).reloadConfig();
        verifyNoInteractions(message, publisher);
    }

    @Test
    void everyBadSettingIsNamedInOneRefusal() {
        var cfg = new YamlConfiguration();
        cfg.set("economy.starting-balance", "abc");
        cfg.set("tax.cycles.daily.hour", 24);
        assertThat(CoreConfigValidation.problems(cfg))
                .hasSize(2)
                .anyMatch(p -> p.startsWith("economy.starting-balance"))
                .anyMatch(p -> p.startsWith("tax.cycles.daily.hour"));
    }

    @Test
    void theShippedConfigurationIsValid() throws Exception {
        var shipped = new YamlConfiguration();
        try (var in = getClass().getResourceAsStream("/config.yml")) {
            shipped.loadFromString(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        assertThat(CoreConfigValidation.problems(shipped)).isEmpty();
    }
}
