import type { FirmReportHeader } from '@/lib/sql/firm';

/**
 * The firm fields admin tools change, as recorded before and after. Shared by
 * the firm and names actions so a firm change reads the same in the audit log
 * whichever page made it. (Not in a 'use server' file, which may only export
 * server actions.)
 */
export function firmSnapshot(f: FirmReportHeader | null) {
  return f && {
    displayName: f.display_name,
    discordUrl: f.discord_url,
    hqRegion: f.hq_region,
    archived: f.archived === 1,
    proprietorUuid: f.proprietor_uuid,
    totalBalance: f.total_balance,
  };
}
