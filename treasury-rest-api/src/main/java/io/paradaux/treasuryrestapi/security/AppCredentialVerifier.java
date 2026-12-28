package io.paradaux.treasuryrestapi.security;

import io.paradaux.treasuryrestapi.mapper.AppGrantMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperAppMapper;
import io.paradaux.treasuryrestapi.model.apps.AppCredential;
import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import io.paradaux.treasuryrestapi.service.AppSchema;
import io.paradaux.treasuryrestapi.util.Secrets;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Verifies app credentials, {@code hbapp_<credentialId>_<secret>}. It establishes who is
 * calling and which of the app's grants the request names; what that app and grant may do is
 * decided by the services.
 */
@Component
public class AppCredentialVerifier {

    public static final String PREFIX = "hbapp_";

    private static final Pattern TOKEN = Pattern.compile("hbapp_([1-9][0-9]{0,17})_([A-Za-z0-9_-]{43})");

    private final AppSchema schema;
    private final DeveloperAppMapper apps;
    private final AppGrantMapper grants;

    public AppCredentialVerifier(AppSchema schema, DeveloperAppMapper apps, AppGrantMapper grants) {
        this.schema = schema;
        this.apps = apps;
        this.grants = grants;
    }

    /** @param grantHeader the {@code X-Grant-Id} header, or {@code null} */
    public AppCaller verify(String token, String grantHeader) {
        Matcher m = TOKEN.matcher(token);
        if (!m.matches() || !schema.present()) throw invalid();
        AppCredential credential = apps.findCredential(Long.parseLong(m.group(1)));
        byte[] offered = Secrets.sha256(m.group(2));
        if (credential == null || !MessageDigest.isEqual(offered, credential.getSecretHash())) throw invalid();
        if (credential.isRevoked() || "DELETED".equals(credential.getAppStatus())) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "TOKEN_REVOKED", "This credential has been revoked.");
        }
        AppGrant grant = grantHeader == null ? null : grants.findByPublicId(grantHeader);
        if (grant == null || grant.getAppId() != credential.getAppId()) {
            return new AppCaller(credential.getAppId(), credential.getCredentialId(), null, null);
        }
        return new AppCaller(
                credential.getAppId(), credential.getCredentialId(), grant.getGrantId(), grant.getApproverUuid());
    }

    private static TokenException invalid() {
        return new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "The credential is not valid.");
    }
}
