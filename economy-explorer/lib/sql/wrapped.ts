import 'server-only';
import { sql, type SqlBool } from 'kysely';
import { db, binToUuid, uuidToBin } from '@/lib/db';
import { WRAPPED_PAGE_SIZE, type WrappedSort } from '@/lib/wrapped';

// Treasury Wrapped (PAR-654): the staff page over treasury_wrapped (V68). Read
// only. Every statement is bounded: the list returns one page and reads the
// recap and facts documents of that page alone, and the summary is one
// aggregate over an edition (about 13,000 rows in production) that the service
// caches. Players come from economy_players by primary key.
//
// Index use: edition filters use idx_tw_edition and the primary key; names use
// the unique name_lower index.


export interface WrappedEdition { edition: number; recaps: number }

export interface WrappedSummary {
  total: number;
  /** Players below the season's full-story threshold: the short recap. */
  short: number;
  full: number;
  withCaptions: number;
  opened: number;
  /** Title of each recap's last screen, most common first. */
  personas: { persona: string; recaps: number }[];
}

export interface WrappedListItem {
  uuid: string;
  name: string;
  /** False when economy_players has no row and the name comes from the stored figures. */
  nameKnown: boolean;
  persona: string | null;
  short: boolean;
  transactions: number | null;
  hasCaptions: boolean;
  builtAt: Date;
  openedAt: Date | null;
}

export interface WrappedQuery {
  edition: number;
  q: string;
  sort: WrappedSort;
  desc: boolean;
  page: number;
}

export interface WrappedRecapRow {
  uuid: string;
  name: string;
  accountId: number;
  facts: string;
  captions: string | null;
  recap: string;
  builtAt: Date;
  openedAt: Date | null;
}

const UUID_RE = /^[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}$/i;
/** MariaDB's path for the title of the last screen; `[last]` needs a newer server than production's. */
const PERSONA = sql`JSON_UNQUOTE(JSON_EXTRACT(w.recap, CONCAT('$.screens[', JSON_LENGTH(w.recap, '$.screens') - 1, '].title')))`;
const IS_SHORT = sql`CAST(JSON_VALUE(w.facts, '$.days') AS UNSIGNED) < CAST(JSON_VALUE(w.facts, '$.season.fullStoryDays') AS UNSIGNED)`;

function escapeLike(text: string): string {
  return text.replace(/[\\%_]/g, (c) => `\\${c}`);
}

/** A name search, or an exact UUID. Null when there is nothing to search for. */
function searchCondition(q: string) {
  const term = q.trim().slice(0, 64);
  if (!term) return null;
  if (UUID_RE.test(term)) return sql<SqlBool>`w.player_uuid_bin = ${uuidToBin(term.toLowerCase())}`;
  return sql<SqlBool>`p.name_lower LIKE ${`%${escapeLike(term.toLowerCase())}%`}`;
}

export async function listWrappedEditions(): Promise<WrappedEdition[]> {
  const r = await sql<{ edition: number; recaps: string | number }>`
    SELECT edition, COUNT(*) AS recaps FROM treasury_wrapped GROUP BY edition ORDER BY edition DESC
  `.execute(db);
  return r.rows.map((row) => ({ edition: Number(row.edition), recaps: Number(row.recaps) }));
}

/** One pass over the edition for the totals, one for the personas. Run it through a cache. */
export async function summariseWrapped(edition: number): Promise<WrappedSummary> {
  const totals = await sql<{ total: string | number; short: string | number | null; with_captions: string | number | null; opened: string | number | null }>`
    SET STATEMENT max_statement_time = 10 FOR
    SELECT COUNT(*) AS total, SUM(${IS_SHORT}) AS short, SUM(w.captions IS NOT NULL) AS with_captions, SUM(w.opened_at IS NOT NULL) AS opened
    FROM treasury_wrapped w WHERE w.edition = ${edition}
  `.execute(db);
  const personas = await sql<{ persona: string | null; recaps: string | number }>`
    SET STATEMENT max_statement_time = 10 FOR
    SELECT ${PERSONA} AS persona, COUNT(*) AS recaps
    FROM treasury_wrapped w WHERE w.edition = ${edition}
    GROUP BY persona ORDER BY recaps DESC, persona
  `.execute(db);
  const t = totals.rows[0];
  const total = Number(t?.total ?? 0);
  const short = Number(t?.short ?? 0);
  return {
    total, short, full: total - short,
    withCaptions: Number(t?.with_captions ?? 0),
    opened: Number(t?.opened ?? 0),
    personas: personas.rows.map((row) => ({ persona: row.persona ?? 'Unreadable recap', recaps: Number(row.recaps) })),
  };
}

export async function countWrapped(query: Pick<WrappedQuery, 'edition' | 'q'>): Promise<number> {
  const search = searchCondition(query.q);
  const r = await sql<{ c: string | number }>`
    SELECT COUNT(*) AS c FROM treasury_wrapped w
    ${search ? sql`LEFT JOIN economy_players p ON p.player_uuid_bin = w.player_uuid_bin` : sql``}
    WHERE w.edition = ${query.edition} ${search ? sql`AND ${search}` : sql``}
  `.execute(db);
  return Number(r.rows[0]?.c ?? 0);
}

/**
 * One page. The inner query picks and orders the page from the small columns;
 * only those rows then have their recap and facts read.
 */
export async function listWrapped(query: WrappedQuery): Promise<WrappedListItem[]> {
  const search = searchCondition(query.q);
  const dir = query.desc ? sql`DESC` : sql`ASC`;
  const order = query.sort === 'built' ? sql`w.built_at`
    : query.sort === 'opened' ? sql`w.opened_at`
    : sql`p.name_lower`;
  const outerOrder = query.sort === 'built' ? sql`k.built_at`
    : query.sort === 'opened' ? sql`k.opened_at`
    : sql`k.name_lower`;
  const offset = (Math.max(1, query.page) - 1) * WRAPPED_PAGE_SIZE;
  const r = await sql<{
    player_uuid_bin: Buffer; current_name: string | null; fact_name: string | null; persona: string | null;
    is_short: string | number | null; txns: string | null; has_captions: number; built_at: Date; opened_at: Date | null;
  }>`
    SELECT k.player_uuid_bin, k.current_name, k.has_captions, k.built_at, k.opened_at,
           JSON_VALUE(w.facts, '$.name') AS fact_name, JSON_VALUE(w.facts, '$.txns') AS txns,
           ${IS_SHORT} AS is_short, ${PERSONA} AS persona
    FROM (
      SELECT w.player_uuid_bin, p.current_name, p.name_lower, (w.captions IS NOT NULL) AS has_captions, w.built_at, w.opened_at
      FROM treasury_wrapped w
      LEFT JOIN economy_players p ON p.player_uuid_bin = w.player_uuid_bin
      WHERE w.edition = ${query.edition} ${search ? sql`AND ${search}` : sql``}
      ORDER BY ${order} ${dir}, w.player_uuid_bin ASC
      LIMIT ${WRAPPED_PAGE_SIZE} OFFSET ${offset}
    ) k
    JOIN treasury_wrapped w ON w.player_uuid_bin = k.player_uuid_bin AND w.edition = ${query.edition}
    ORDER BY ${outerOrder} ${dir}, k.player_uuid_bin ASC
  `.execute(db);
  return r.rows.map((row) => ({
    uuid: binToUuid(row.player_uuid_bin),
    name: row.current_name ?? row.fact_name ?? binToUuid(row.player_uuid_bin),
    nameKnown: row.current_name !== null,
    persona: row.persona,
    short: row.is_short !== null && Number(row.is_short) === 1,
    transactions: row.txns === null ? null : Number(row.txns),
    hasCaptions: Number(row.has_captions) === 1,
    builtAt: row.built_at,
    openedAt: row.opened_at,
  }));
}

/**
 * MariaDB reports a LONGTEXT with a JSON_VALID check as JSON, and mysql2 then
 * hands back the parsed value rather than the text. Either way the page works
 * from text, so a parsed value is written back out.
 */
function jsonText(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  return typeof value === 'string' ? value : JSON.stringify(value);
}

export async function findWrapped(uuid: string, edition: number): Promise<WrappedRecapRow | null> {
  const r = await sql<{
    current_name: string | null; account_id: number; facts: unknown; captions: unknown; recap: unknown; built_at: Date; opened_at: Date | null;
  }>`
    SELECT p.current_name, w.account_id, w.facts, w.captions, w.recap, w.built_at, w.opened_at
    FROM treasury_wrapped w
    LEFT JOIN economy_players p ON p.player_uuid_bin = w.player_uuid_bin
    WHERE w.player_uuid_bin = ${uuidToBin(uuid)} AND w.edition = ${edition}
  `.execute(db);
  const row = r.rows[0];
  if (!row) return null;
  const facts = jsonText(row.facts) ?? '{}';
  let name = row.current_name;
  if (name === null) {
    try {
      const fromFacts = (JSON.parse(facts) as { name?: unknown }).name;
      name = typeof fromFacts === 'string' ? fromFacts : null;
    } catch { name = null; }
  }
  return {
    uuid, name: name ? name : uuid, accountId: row.account_id,
    facts, captions: jsonText(row.captions), recap: jsonText(row.recap) ?? '{}', builtAt: row.built_at, openedAt: row.opened_at,
  };
}
