package io.paradaux.treasuryrestapi.service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Reads a domain's verification file: https only through the webhook target policy, no
 * redirects, a short timeout and a small body cap.
 */
@Component
public class AppDomainFetcher {

    static final String PATH = "/.well-known/hibernia-app.txt";
    static final int MAX_BYTES = 4096;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final WebhookTargetPolicy policy;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public AppDomainFetcher(WebhookTargetPolicy policy) {
        this.policy = policy;
    }

    /** @return the body of a 200 answer within the cap, otherwise {@code null} */
    public String fetch(String host) {
        try {
            return read(policy.validate("https://" + host + PATH));
        } catch (RuntimeException e) {
            return null;
        }
    }

    String read(URI uri) {
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(
                HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET().build(), info -> new Capped());
        try {
            HttpResponse<String> response = future.get(TIMEOUT.toMillis() + 1000, TimeUnit.MILLISECONDS);
            return response.statusCode() == 200 ? response.body() : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            future.cancel(true);
        }
    }

    /** Collects up to {@link #MAX_BYTES}; a longer body fails the request. */
    private static final class Capped implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (bytes.size() + buffer.remaining() > MAX_BYTES) {
                    subscription.cancel();
                    result.completeExceptionally(new IllegalStateException("Body too large"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toString(StandardCharsets.UTF_8));
        }
    }
}
