package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AppDomainFetcherTest {

    private final AppDomainFetcher fetcher = new AppDomainFetcher(WebhookTargetPolicy.strict());
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        answer("/small", 200, "code");
        answer("/large", 200, "x".repeat(AppDomainFetcher.MAX_BYTES + 1));
        answer("/missing", 404, "code");
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/small");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void answer(String path, int status, String body) {
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private String read(String path) {
        return fetcher.read(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path));
    }

    @Test
    void readsOnlyASmallBodyFromA200WithoutRedirects() {
        assertThat(read("/small")).isEqualTo("code");
        assertThat(read("/large")).isNull();
        assertThat(read("/missing")).isNull();
        assertThat(read("/redirect")).isNull();
    }

    @Test
    void privateHostsAreNeverFetched() {
        assertThat(fetcher.fetch("localhost")).isNull();
    }
}
