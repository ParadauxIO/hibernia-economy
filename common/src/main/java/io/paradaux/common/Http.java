package io.paradaux.common;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * The one way production code builds a JDK {@link HttpClient} (ADT-299). A client
 * made with the JDK's no-argument factory has no connect timeout, so a host
 * that does not answer holds the calling thread; this factory always sets one.
 * {@code HttpClientUsageTest} fails the build on a direct call to that factory
 * in any module's production source.
 */
public final class Http {

    /** Time allowed to open a connection. */
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private Http() {}

    /** A client with {@link #CONNECT_TIMEOUT}. Set a request timeout on each request. */
    public static HttpClient client() {
        return builder().build();
    }

    /** A builder that already carries {@link #CONNECT_TIMEOUT}, for callers that need more options. */
    public static HttpClient.Builder builder() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT);
    }
}
