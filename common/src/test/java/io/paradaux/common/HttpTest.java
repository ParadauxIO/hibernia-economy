package io.paradaux.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.http.HttpClient;
import org.junit.jupiter.api.Test;

class HttpTest {

    @Test
    void clientAlwaysHasAConnectTimeout() {
        assertEquals(Http.CONNECT_TIMEOUT, Http.client().connectTimeout().orElseThrow());
    }

    @Test
    void builderCarriesTheConnectTimeoutAndStaysConfigurable() {
        HttpClient client =
                Http.builder().followRedirects(HttpClient.Redirect.NEVER).build();
        assertEquals(Http.CONNECT_TIMEOUT, client.connectTimeout().orElseThrow());
        assertEquals(HttpClient.Redirect.NEVER, client.followRedirects());
    }
}
