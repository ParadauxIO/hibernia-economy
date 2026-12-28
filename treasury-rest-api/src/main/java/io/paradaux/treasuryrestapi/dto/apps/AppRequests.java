package io.paradaux.treasuryrestapi.dto.apps;

/** Request and response bodies of the Explorer-facing app routes. */
public final class AppRequests {

    private AppRequests() {}

    public record Created(String appId) {}

    public record Submit(Integer termsVersion) {}

    /** The credential token is returned here and nowhere else. */
    public record Credential(long credentialId, String token) {
        @Override
        public String toString() {
            return "Credential[credentialId=" + credentialId + "]";
        }
    }

    public record AddAddress(String cidr, String label) {}

    public record Address(long addressId, String cidr) {}

    public record AddDomain(String host) {}

    public record DomainCode(String code) {}

    public record DomainVerified(boolean verified) {}

    public record SetWebhook(String targetUrl, Boolean active) {}

    /** The signing secret: present only when it was just created or rotated. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record WebhookSecret(String secret) {
        @Override
        public String toString() {
            return "WebhookSecret[]";
        }
    }

    public record Connect(
            String decision,
            Long versionId,
            String linkToken,
            Long accountId,
            String paymentLimit,
            String dailyLimit,
            Integer expiresInDays) {
        @Override
        public String toString() {
            return "Connect[decision=" + decision + ", versionId=" + versionId + ", accountId=" + accountId + "]";
        }
    }

    public record Connected(String grantId, String status, String returnUrl) {}

    public record Limits(String paymentLimit, String dailyLimit) {}

    public record Decision(String decision, String note) {}

    public record Reason(String reason) {}
}
