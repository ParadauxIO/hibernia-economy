-- PAR-144. Run read-only on Realty after V23, separately from the economy DB.
-- Region names come from ledger memos. Keep every matching world and any
-- historical assignments even if a region or contract has since been deleted.
-- Replace the example regions when investigating a different ledger window.
WITH candidates AS (
    SELECT 'example-shop' AS region
    UNION ALL SELECT 'example-apartment'
), assignments AS (
    SELECT r.worldGuardRegionId AS region, r.worldId, 'CURRENT' AS source,
           l.leaseholdContractId AS record_id, NULL AS event_time,
           NULL AS event_type, l.landlordPartyId AS party_id
    FROM RealtyRegion r
    JOIN candidates c ON c.region = r.worldGuardRegionId
    LEFT JOIN LeaseholdContract l ON l.realtyRegionId = r.realtyRegionId
    UNION ALL
    SELECT h.worldGuardRegionId, h.worldId, 'HISTORY', h.historyId,
           h.eventTime, h.eventType, h.landlordPartyId
    FROM LeaseholdHistory h
    JOIN candidates c ON c.region = h.worldGuardRegionId
)
SELECT c.region, a.worldId, a.source, a.record_id, a.event_time, a.event_type,
       a.party_id, p.kind, pp.playerUuid, gp.groupName, ap.accountId, ap.accountKind,
       CASE
           WHEN a.source IS NULL THEN 'NO_REGION_OR_HISTORY'
           WHEN a.party_id IS NULL THEN 'NO_CURRENT_LEASE'
           WHEN pp.playerUuid IS NOT NULL THEN 'PERSONAL'
           WHEN ap.accountId IS NOT NULL THEN 'CHECK_ACCOUNT_ID'
           ELSE 'INCOMPLETE_PARTY'
       END AS review
FROM candidates c
LEFT JOIN assignments a ON a.region = c.region
LEFT JOIN Party p ON p.partyId = a.party_id
LEFT JOIN PersonalParty pp ON pp.partyId = p.partyId
LEFT JOIN GroupParty gp ON gp.partyId = p.partyId
LEFT JOIN AccountParty ap ON ap.partyId = COALESCE(gp.accountPartyId, p.partyId)
ORDER BY c.region, a.worldId, a.source, a.event_time, a.record_id;
