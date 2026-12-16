package io.paradaux.treasuryrestapi.controller;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("prod")
@SpringBootTest(properties = "api.jwt-secret=test-jwt-secret-32-or-more-characters-of-deterministic-fixture-data")
class SwaggerGatewayIT extends EmbeddedDbIT {

    @Test
    void swaggerUsesThePrefixStrippedByTheGateway() throws Exception {
        var redirect = gatewayGet("/swagger-ui.html");
        assertThat(redirect.getRedirectedUrl()).endsWith("/economy/swagger-ui/index.html");

        var initializer = gatewayGet("/swagger-ui/swagger-initializer.js");
        assertThat(initializer.getContentAsString()).contains("/economy/v3/api-docs/swagger-config");

        var json = JsonMapper.builder().build();
        var config = json.readTree(gatewayGet("/v3/api-docs/swagger-config").getContentAsByteArray());
        assertThat(config.path("url").asString()).isEqualTo("/economy/v3/api-docs");

        var spec = json.readTree(gatewayGet("/v3/api-docs").getContentAsByteArray());
        assertThat(spec.at("/servers/0/url").asString()).isEqualTo("https://api.democracycraft.net/economy");
    }

    private MockHttpServletResponse gatewayGet(String path) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get(path)
                        .header("X-Forwarded-Host", "api.democracycraft.net")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Prefix", "/economy"))
                .andReturn()
                .getResponse();
    }
}
