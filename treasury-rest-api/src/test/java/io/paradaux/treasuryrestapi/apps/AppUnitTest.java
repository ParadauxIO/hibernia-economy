package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.security.AppCredentialVerifier;
import io.paradaux.treasuryrestapi.security.TokenException;
import io.paradaux.treasuryrestapi.service.AppSchema;
import io.paradaux.treasuryrestapi.util.Cidr;
import io.paradaux.treasuryrestapi.util.DiscordWebhook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AppUnitTest {

    @Test
    void beforeTheMigrationACredentialIsRejectedWithoutTouchingItsTables() {
        AppSchema schema = mock(AppSchema.class);
        DeveloperAppMapper apps = mock(DeveloperAppMapper.class);
        AppGrantMapper grants = mock(AppGrantMapper.class);
        var verifier = new AppCredentialVerifier(schema, apps, grants);

        assertThatThrownBy(() -> verifier.verify("hbapp_1_" + "a".repeat(43), "x"))
                .isInstanceOfSatisfying(
                        TokenException.class,
                        e -> assertThat(e.getStatus().value()).isEqualTo(401));
        verifyNoInteractions(apps, grants);
    }

    @ParameterizedTest
    @CsvSource({
        "8.8.8.200/24, 8.8.8.0/24",
        "8.8.4.4, 8.8.4.4/32",
        "2606:4700:0000:00ff::1/48, 2606:4700::/48",
        "2606:4700::1111, 2606:4700::1111/128"
    })
    void rangesAreStoredCanonically(String raw, String canonical) {
        assertThat(Cidr.parse(raw).toString()).isEqualTo(canonical);
        assertThat(Cidr.parse(raw).isDeclarable()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "8.8.0.0/23",
                "2606:4700::/47",
                "0.0.0.0/0",
                "10.1.2.0/24",
                "100.64.0.1",
                "127.0.0.1",
                "169.254.169.254",
                "172.16.0.1",
                "192.168.1.1",
                "224.0.0.1",
                "::1",
                "::/48",
                "fe80::1",
                "fc00::/48",
                "ff02::1",
                "64:ff9b::/48",
                "100::/64",
                "2001:db8::/48",
                "3fff::/48",
                "::ffff:10.0.0.1"
            })
    void wideAndSpecialRangesAreNotDeclarable(String raw) {
        Cidr cidr = Cidr.parse(raw);
        assertThat(cidr).isNotNull();
        assertThat(cidr.isDeclarable()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"localhost", "example.com", "8.8.8", "8.8.8.8/33", "8.8.8.8/-1", "fe80::1%eth0", "8.8.8.8/"})
    void onlyIpLiteralsParse(String raw) {
        assertThat(Cidr.parse(raw)).isNull();
    }

    @Test
    void containmentFollowsThePrefix() {
        Cidr range = Cidr.parse("8.8.8.0/25");
        assertThat(range.contains("8.8.8.127")).isTrue();
        assertThat(range.contains("::ffff:8.8.8.1")).isTrue();
        assertThat(range.contains("8.8.8.128")).isFalse();
        assertThat(range.contains("2606:4700::1")).isFalse();
        assertThat(range.contains(null)).isFalse();
    }

    @Test
    void discordMessagesNameTheGrantWithoutFormattingOrPings() {
        var message = DiscordWebhook.appEvent("grant.approved", "a_b", "@everyone [x](y)", "ACTIVE");
        assertThat(message.content())
                .isEqualTo("App event · grant.approved · Player: a\\_b"
                        + " · Account: \\@everyone \\[x\\]\\(y\\) · Status: ACTIVE");
        assertThat(message.allowedMentions().parse()).isEmpty();
        assertThat(DiscordWebhook.appEvent("app.approved", null, null, null).content())
                .isEqualTo("App event · app.approved");
    }
}
