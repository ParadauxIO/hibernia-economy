package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.util.DiscordWebhook;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Tells staff about an app's address changes on Discord, when a staff webhook is
 * configured. Sent after the change commits, without waiting; a failure is logged only.
 */
@Component
public class AppStaffNotifier {

    private static final Logger log = LoggerFactory.getLogger(AppStaffNotifier.class);

    private final ObjectMapper json;
    private final URI target;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public AppStaffNotifier(ObjectMapper json, @Value("${treasury.apps.staff-discord-webhook:}") String url) {
        this.json = json;
        URI parsed = url.isBlank() ? null : URI.create(url.trim());
        if (parsed != null && !("https".equals(parsed.getScheme()) && DiscordWebhook.isDiscordWebhook(parsed))) {
            log.warn("treasury.apps.staff-discord-webhook is not a Discord webhook URL; staff are not notified");
            parsed = null;
        }
        this.target = parsed;
    }

    /** @param message plain text; mentions are suppressed */
    public void afterCommit(String message) {
        if (target == null) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send(message);
            }
        });
    }

    private void send(String message) {
        try {
            byte[] body =
                    json.writeValueAsBytes(Map.of("content", message, "allowed_mentions", Map.of("parse", List.of())));
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            var unused = http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, error) -> {
                        if (error != null || response.statusCode() >= 300) {
                            log.warn("Staff notification was not accepted");
                        }
                    });
        } catch (RuntimeException e) {
            log.warn("Staff notification failed: {}", e.getClass().getSimpleName());
        }
    }
}
