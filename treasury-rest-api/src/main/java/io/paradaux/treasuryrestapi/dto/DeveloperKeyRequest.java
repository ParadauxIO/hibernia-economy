package io.paradaux.treasuryrestapi.dto;

public record DeveloperKeyRequest(String type, Long firmId, Long accountId, String label) {}
