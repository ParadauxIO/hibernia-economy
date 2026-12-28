package io.paradaux.treasuryrestapi.dto.apps;

import java.util.List;

/** The reviewed details of an app. {@code ownerFirmId} is read only when the app is created. */
public record AppFields(
        Long ownerFirmId,
        String name,
        String description,
        List<String> permissions,
        String permissionReason,
        String returnUrl,
        String websiteUrl,
        String discordUrl,
        String sourceUrl,
        String supportContact,
        String discordHandle,
        String backupContact,
        String hostingProvider) {}
