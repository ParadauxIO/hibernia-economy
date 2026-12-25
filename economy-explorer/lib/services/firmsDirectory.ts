import 'server-only';
import { memo } from '@/lib/cache';
import { getFirmsDirectory } from '@/lib/services/firm';
import type { FirmDirectoryRow } from '@/lib/sql/firm';
import { firmsTable, type FirmsTableState } from '@/lib/tables/firms';
import { serializeTableState } from '@/lib/tables/core';

/**
 * The firm directory page, with typed searches and custom filters cached
 * briefly too: identical requests share one directory query, and Redis drops the
 * entries after a few minutes.
 */
export function getFirmsDirectoryPage(state: FirmsTableState): Promise<{ rows: FirmDirectoryRow[]; total: number }> {
  return memo(`firms-dir-page:v1:${serializeTableState(state, firmsTable)}`, 60_000, () => getFirmsDirectory(state), { persistMs: 5 * 60_000 });
}
