package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import io.paradaux.treasury.internal.model.config.BytebinConfiguration;
import io.paradaux.treasury.services.BytebinService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class BytebinServiceImpl implements BytebinService {

    /** Time allowed to connect to the paste host. */
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /** Time allowed for one upload request, so a stalled host cannot hold a worker thread. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    private final BytebinConfiguration config;
    private final HttpClient httpClient;
    private final Duration requestTimeout;

    @Inject
    public BytebinServiceImpl(BytebinConfiguration config) {
        this(config, REQUEST_TIMEOUT);
    }

    BytebinServiceImpl(BytebinConfiguration config, Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        this.config = config;
        this.httpClient =
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public String upload(String content, String contentType) {
        try {
            byte[] compressed = gzip(content.getBytes(StandardCharsets.UTF_8));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(config.getPostUrl()))
                    .timeout(requestTimeout)
                    .header("Content-Type", contentType)
                    .header("Content-Encoding", "gzip")
                    .header("User-Agent", "Treasury-Plugin/1.0")
                    .header("Bytebin-Max-Reads", "1")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(compressed))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("Bytebin upload returned status {} for {}", response.statusCode(), config.getPostUrl());
                throw new IllegalStateException("Bytebin upload failed with status " + response.statusCode());
            }

            String url = config.getBaseUrl() + extractKey(response.body());
            log.debug("Bytebin upload OK ({} bytes compressed) -> {}", compressed.length, url);
            return url;
        } catch (HttpTimeoutException e) {
            log.warn("Bytebin upload timed out: {}", e.getMessage());
            throw new IllegalStateException("Failed to upload content to Bytebin", e);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Bytebin upload failed: {}", e.getMessage());
            throw new IllegalStateException("Failed to upload content to Bytebin", e);
        }
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(data);
        }
        return baos.toByteArray();
    }

    // Match "key" : "<value>" tolerant of whitespace and key ordering, instead of the
    // old hand-rolled quote-offset arithmetic that broke on any formatting change and
    // could throw StringIndexOutOfBounds or return a wrong key (ADT bytebin-key-parsing-fragile).
    private static final java.util.regex.Pattern KEY_PATTERN =
            java.util.regex.Pattern.compile("\"key\"\\s*:\\s*\"([^\"]+)\"");

    private static String extractKey(String responseBody) {
        java.util.regex.Matcher m = KEY_PATTERN.matcher(responseBody);
        if (!m.find()) {
            throw new IllegalStateException("Bytebin response did not contain a key");
        }
        String key = m.group(1);
        // The key is concatenated straight into a URL; reject anything not a valid token.
        if (key.isBlank() || !key.matches("[A-Za-z0-9._~-]+")) {
            throw new IllegalStateException("Bytebin response key is not URL-safe: " + key);
        }
        return key;
    }
}
