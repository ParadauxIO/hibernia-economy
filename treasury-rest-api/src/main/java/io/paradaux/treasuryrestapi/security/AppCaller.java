package io.paradaux.treasuryrestapi.security;

import java.util.UUID;

/**
 * The principal of a request made with developer-app credentials (PAR-659).
 *
 * @param appId        {@code developer_app.app_id}
 * @param credentialId {@code developer_app_credential.credential_id}
 * @param grantId      {@code developer_app_grant.grant_id}, or {@code null} on a route that names no grant
 * @param approverUuid the player who approved the grant, or {@code null} when there is none
 */
public record AppCaller(long appId, long credentialId, Long grantId, UUID approverUuid) {}
