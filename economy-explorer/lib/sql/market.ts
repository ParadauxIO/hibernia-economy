import 'server-only';
import { sql, type RawBuilder, type SqlBool } from 'kysely';
import { db, binToUuid, uuidToBin } from '@/lib/db';
import { afterCursor, orderByTime, readDir, type KeysetPage } from '@/lib/sql/keyset';
import { compileTableState, defineColumnMap, likeContains } from '@/lib/sql/tableState';
import { itemsTable, type ItemsTableState } from '@/lib/tables/items';
import { shopsTable, type ShopsTableState } from '@/lib/tables/shops';

// Ports of MarketReadMapper (~290 LOC of @Select). All public unless the
// query selects customer_uuid_bin — those callers gate access in the page.

export interface MarketItemRow {
  item_key: string;
  material: string | null;
  item_name: string | null;
  item_custom: number;
  trade_count: number;
  total_quantity: number;
  total_volume: string;
}

export interface MarketSaleRow {
  sale_id: number;
  txn_id: number;
  occurred_at: Date | null;
  direction: 'BUY' | 'SELL' | string;
  quantity: number;
  unit_price: string;
  total_price: string;
  tax_amount: string;
  material: string | null;
  item_key: string;
  item_name: string | null;
  item_custom: number;
  admin_shop: number;
  shop_account_type: string | null;
  shop_firm_id: number | null;
  shop_owner_uuid: string | null;
  owner_name: string | null;
  world: string | null;
  sign_x: number | null;
  sign_y: number | null;
  sign_z: number | null;
  shop_stock: number | null;
  customer_uuid?: string | null;
  customer_name?: string | null;
}

export interface MarketFirmRow {
  firm_id: number;
  display_name: string | null;
  sale_count: number;
  total_quantity: number;
  total_volume: string;
}

export interface MarketShopRow {
  shop_id: number;
  world: string | null;
  sign_x: number;
  sign_y: number;
  sign_z: number;
  admin_shop: number;
  shop_account_type: string | null;
  shop_firm_id: number | null;
  shop_owner_uuid: string | null;
  owner_name: string | null;
  material: string | null;
  item_key: string;
  item_name: string | null;
  item_custom: number;
  buy_price: string | null;
  sell_price: string | null;
  batch_qty: number;
  current_stock: number | null;
  current_space: number | null;
  stock_at: Date | null;
  last_seen: Date | null;
  active: number;
}

// ── Items ────────────────────────────────────────────────────────────────

export async function topItems(days: number, limit: number): Promise<MarketItemRow[]> {
  const r = await sql<RawMarketItem>`
    SELECT item_key, MAX(material) AS material, MAX(item_name) AS item_name,
           MAX(item_custom) AS item_custom, COUNT(*) AS trade_count,
           COALESCE(SUM(quantity),0) AS total_quantity, COALESCE(SUM(total_price),0.00) AS total_volume
    FROM chestshop_sale
    WHERE occurred_at >= NOW() - INTERVAL ${days} DAY
    GROUP BY item_key ORDER BY trade_count DESC LIMIT ${limit}
  `.execute(db);
  return r.rows.map(toMarketItemRow);
}

export async function listItemSales(itemKey: string, limit: number, offset: number): Promise<MarketSaleRow[]> {
  const r = await sql<RawSale>`
    SELECT cs.sale_id, cs.txn_id, cs.occurred_at, cs.direction, cs.quantity, cs.unit_price,
           cs.total_price, cs.tax_amount, cs.material, cs.item_key, cs.item_name, cs.item_custom,
           cs.is_admin_shop AS admin_shop, cs.shop_account_type, cs.shop_firm_id, cs.shop_owner_uuid_bin,
           COALESCE(f.display_name, fp.current_name, a.display_name) AS owner_name,
           cs.world, cs.sign_x, cs.sign_y, cs.sign_z, cs.shop_stock
    FROM chestshop_sale cs
    LEFT JOIN firm f ON f.firm_id = cs.shop_firm_id
    LEFT JOIN accounts a ON a.account_id = cs.shop_account_id
    LEFT JOIN economy_players fp ON fp.player_uuid_bin = cs.shop_owner_uuid_bin
    WHERE cs.item_key = ${itemKey}
    ORDER BY cs.occurred_at DESC, cs.sale_id DESC LIMIT ${limit} OFFSET ${offset}
  `.execute(db);
  return r.rows.map(toSaleRow);
}

// ── Market firms ─────────────────────────────────────────────────────────

/** A market firm with what it took in over a day window. */
export interface RankedMarketFirmRow extends MarketFirmRow {
  /** Inflows to the firm's active accounts over the window, leaving out transfers between its own accounts. */
  income: string;
}

/**
 * Firms that have run shops, ranked by income over [from, to] (inclusive
 * 'YYYY-MM-DD' UTC days): the inflows to their active accounts in
 * explorer_rollup_account_day, leaving out transfers between the firm's own
 * accounts. Firms with none rank last, then by id. The all-time sale totals are
 * read only for the page's firms.
 */
export async function listMarketFirms(limit: number, offset: number, from: string, to: string): Promise<RankedMarketFirmRow[]> {
  const ranked = await sql<{ firm_id: number; display_name: string | null; income: string }>`
    SELECT f.firm_id, f.display_name, COALESCE(SUM(d.inflow), 0.00) AS income
    FROM firm f
    LEFT JOIN firm_accounts fa ON fa.firm_id = f.firm_id AND fa.removed_at IS NULL
    LEFT JOIN explorer_rollup_account_day d ON d.account_id = fa.account_id AND d.day BETWEEN ${from} AND ${to} AND d.is_internal = 0
    WHERE EXISTS (SELECT 1 FROM chestshop_sale cs WHERE cs.shop_firm_id = f.firm_id)
    GROUP BY f.firm_id, f.display_name
    ORDER BY income DESC, f.firm_id ASC LIMIT ${limit} OFFSET ${offset}
  `.execute(db);
  if (ranked.rows.length === 0) return [];
  const totals = await sql<{ firm_id: number; sale_count: string | number; total_quantity: string | number; total_volume: string }>`
    SELECT shop_firm_id AS firm_id, COUNT(*) AS sale_count,
           COALESCE(SUM(quantity),0) AS total_quantity, COALESCE(SUM(total_price),0.00) AS total_volume
    FROM chestshop_sale WHERE shop_firm_id IN (${sql.join(ranked.rows.map((r) => r.firm_id))}) GROUP BY shop_firm_id
  `.execute(db);
  const byFirm = new Map(totals.rows.map((t) => [t.firm_id, t]));
  return ranked.rows.map((row) => {
    const t = byFirm.get(row.firm_id);
    return {
      firm_id: row.firm_id,
      display_name: row.display_name,
      income: row.income,
      sale_count: Number(t?.sale_count ?? 0),
      total_quantity: Number(t?.total_quantity ?? 0),
      total_volume: t?.total_volume ?? '0.00',
    };
  });
}

export async function countMarketFirms(): Promise<number> {
  const r = await sql<{ c: string | number }>`SELECT COUNT(DISTINCT shop_firm_id) AS c FROM chestshop_sale WHERE shop_firm_id IS NOT NULL`.execute(db);
  return Number(r.rows[0]?.c ?? 0);
}

/**
 * A firm that has sold at least once, with zero totals: the cheap existence
 * lookup (one `firm` row plus a single-row probe of `idx_cs_firm`) that decides
 * the 404 rule without reading the firm's sales.
 */
export async function getMarketFirmIdentity(firmId: number): Promise<MarketFirmRow | null> {
  const r = await sql<{ firm_id: number; display_name: string | null }>`
    SELECT f.firm_id, f.display_name FROM firm f
    WHERE f.firm_id = ${firmId} AND EXISTS (SELECT 1 FROM chestshop_sale cs WHERE cs.shop_firm_id = f.firm_id)
  `.execute(db);
  const row = r.rows[0];
  if (!row) return null;
  return { firm_id: row.firm_id, display_name: row.display_name, sale_count: 0, total_quantity: 0, total_volume: '0.00' };
}

/**
 * One firm's ChestShop totals. `days = null` means all-time; otherwise the
 * trailing N-day window (the `/firm sales export <firm> <days>` deep link).
 *
 * The window only narrows the FIGURES, never the firm's existence: a firm that
 * has ever sold still resolves (with zero totals) when nothing falls inside the
 * window, so a windowed link can't 404 a real firm. Returns null only for a firm
 * with no ChestShop sales at all. The window is a range in the WHERE, so
 * `idx_cs_firm` is range-scanned instead of every sale of the firm being read.
 */
export async function getMarketFirm(firmId: number, days: number | null = null): Promise<MarketFirmRow | null> {
  const identity = await getMarketFirmIdentity(firmId);
  if (!identity) return null;
  const windowCond = days != null ? sql`AND cs.occurred_at >= NOW() - INTERVAL ${days} DAY` : sql``;
  const r = await sql<{ sale_count: string | number; total_quantity: string | number; total_volume: string }>`
    SELECT COUNT(*) AS sale_count, COALESCE(SUM(cs.quantity),0) AS total_quantity, COALESCE(SUM(cs.total_price),0.00) AS total_volume
    FROM chestshop_sale cs WHERE cs.shop_firm_id = ${firmId} ${windowCond}
  `.execute(db);
  const row = r.rows[0];
  return {
    ...identity,
    sale_count: Number(row?.sale_count ?? 0),
    total_quantity: Number(row?.total_quantity ?? 0),
    total_volume: row?.total_volume ?? identity.total_volume,
  };
}

/** A firm's per-item sales. `days = null` means all-time; otherwise the trailing N-day window. */
export async function listFirmMarketItems(
  firmId: number,
  limit: number,
  offset: number,
  days: number | null = null,
): Promise<MarketItemRow[]> {
  const windowCond = days != null ? sql`AND occurred_at >= NOW() - INTERVAL ${days} DAY` : sql``;
  const r = await sql<RawMarketItem>`
    SELECT item_key, MAX(material) AS material, MAX(item_name) AS item_name,
           MAX(item_custom) AS item_custom, COUNT(*) AS trade_count,
           COALESCE(SUM(quantity),0) AS total_quantity, COALESCE(SUM(total_price),0.00) AS total_volume
    FROM chestshop_sale WHERE shop_firm_id = ${firmId} ${windowCond}
    GROUP BY item_key ORDER BY trade_count DESC, item_name ASC LIMIT ${limit} OFFSET ${offset}
  `.execute(db);
  return r.rows.map(toMarketItemRow);
}

// ── Sales feed (/chestshop/sales, market.sales.read) ─────────────────────
//
// Keyset pages on (occurred_at, sale_id). Every chestshop_sale index is
// (entity, occurred_at) with the primary key appended, so whichever entity
// filter is present drives the page straight off its own index in feed order:
//   customer → idx_cs_customer, owner → idx_cs_owner, firm → idx_cs_firm,
//   item → idx_cs_item, otherwise idx_cs_time.
// A multi-value chip is one ordered, LIMITed branch per value under UNION ALL
// (a sale has one value per column, so branches never overlap). The other
// filters are residual checks. Price and item-name text have no index, so the
// service only sends them inside a bounded date window (SALES_SCAN_WINDOW_DAYS).

export interface SalesFeedQuery {
  customers?: readonly string[] | null;
  owners?: readonly string[] | null;
  firms?: readonly number[] | null;
  items?: readonly string[] | null;
  direction?: 'BUY' | 'SELL' | null;
  /** Total price bounds, exact DECIMAL strings. */
  price?: readonly { op: 'gt' | 'gte' | 'lt' | 'lte' | 'eq'; value: string }[] | null;
  from?: Date | null;
  to?: Date | null;
  /** Literal substring of the item name. */
  itemName?: string | null;
}

type SalesDriver = { column: RawBuilder<unknown>; values: readonly unknown[] } | null;

const PRICE_OPS = { gt: '>', gte: '>=', lt: '<', lte: '<=', eq: '=' } as const;

function salesDriver(q: SalesFeedQuery): { driver: SalesDriver; used: keyof SalesFeedQuery | null } {
  if (q.customers?.length) return { driver: { column: sql`cs.customer_uuid_bin`, values: q.customers.map(uuidToBin) }, used: 'customers' };
  if (q.owners?.length) return { driver: { column: sql`cs.shop_owner_uuid_bin`, values: q.owners.map(uuidToBin) }, used: 'owners' };
  if (q.firms?.length) return { driver: { column: sql`cs.shop_firm_id`, values: q.firms }, used: 'firms' };
  if (q.items?.length) return { driver: { column: sql`cs.item_key`, values: q.items }, used: 'items' };
  return { driver: null, used: null };
}

function salesResiduals(q: SalesFeedQuery, used: keyof SalesFeedQuery | null): RawBuilder<SqlBool>[] {
  const out: RawBuilder<SqlBool>[] = [];
  if (used !== 'customers' && q.customers?.length) out.push(sql<SqlBool>`cs.customer_uuid_bin IN (${sql.join(q.customers.map(uuidToBin))})`);
  if (used !== 'owners' && q.owners?.length) out.push(sql<SqlBool>`cs.shop_owner_uuid_bin IN (${sql.join(q.owners.map(uuidToBin))})`);
  if (used !== 'firms' && q.firms?.length) out.push(sql<SqlBool>`cs.shop_firm_id IN (${sql.join([...q.firms])})`);
  if (used !== 'items' && q.items?.length) out.push(sql<SqlBool>`cs.item_key IN (${sql.join([...q.items])})`);
  if (q.direction) out.push(sql<SqlBool>`cs.direction = ${q.direction}`);
  for (const b of q.price ?? []) out.push(sql<SqlBool>`cs.total_price ${sql.raw(PRICE_OPS[b.op])} CAST(${b.value} AS DECIMAL(19,2))`);
  if (q.from) out.push(sql<SqlBool>`cs.occurred_at >= ${q.from}`);
  if (q.to) out.push(sql<SqlBool>`cs.occurred_at < ${q.to}`);
  if (q.itemName) out.push(sql<SqlBool>`cs.item_name LIKE ${'%' + q.itemName.replace(/[\\%_]/g, (c) => `\\${c}`) + '%'}`);
  return out;
}

function salesBranches(q: SalesFeedQuery, page: KeysetPage | null, limit: number): RawBuilder<unknown> {
  const dir = page ? readDir(page) : 'desc';
  const { driver, used } = salesDriver(q);
  const base = salesResiduals(q, used);
  if (page?.cursor) base.push(afterCursor(sql`cs.occurred_at`, sql`cs.sale_id`, page.cursor, dir));
  const branch = (extra: RawBuilder<SqlBool> | null) => {
    const conds = extra ? [extra, ...base] : base;
    return sql`SELECT cs.sale_id, cs.occurred_at FROM chestshop_sale cs
      ${conds.length ? sql`WHERE ${sql.join(conds, sql` AND `)}` : sql``}
      ${orderByTime(sql`cs.occurred_at`, sql`cs.sale_id`, dir)} LIMIT ${limit}`;
  };
  if (!driver) return branch(null);
  const branches = driver.values.map((v) => branch(sql<SqlBool>`${driver.column} = ${v}`));
  if (branches.length === 1) return branches[0] as RawBuilder<unknown>;
  return sql.join(branches.map((b) => sql`(${b})`), sql` UNION ALL `);
}

/**
 * One keyset page of the sales feed with customer attribution, in read order
 * (`inPageOrder` flips a prev page). Fetches `limit + 1` rows as a probe.
 */
export async function listSalesPage(q: SalesFeedQuery, page: KeysetPage): Promise<MarketSaleRow[]> {
  const probe = page.limit + 1;
  const dir = readDir(page);
  const r = await sql<RawSale & { customer_uuid_bin: Buffer | null; customer_name: string | null }>`
    SELECT cs.sale_id, cs.txn_id, cs.occurred_at, cs.direction, cs.quantity, cs.unit_price,
           cs.total_price, cs.tax_amount, cs.material, cs.item_key, cs.item_name, cs.item_custom,
           cs.is_admin_shop AS admin_shop, cs.shop_account_type, cs.shop_firm_id, cs.shop_owner_uuid_bin,
           COALESCE(f.display_name, fp.current_name, a.display_name) AS owner_name,
           cs.world, cs.sign_x, cs.sign_y, cs.sign_z, cs.shop_stock,
           cs.customer_uuid_bin, cfp.current_name AS customer_name
    FROM (${salesBranches(q, page, probe)}) u
    JOIN chestshop_sale cs ON cs.sale_id = u.sale_id
    LEFT JOIN firm f ON f.firm_id = cs.shop_firm_id
    LEFT JOIN accounts a ON a.account_id = cs.shop_account_id
    LEFT JOIN economy_players fp ON fp.player_uuid_bin = cs.shop_owner_uuid_bin
    LEFT JOIN economy_players cfp ON cfp.player_uuid_bin = cs.customer_uuid_bin
    ${orderByTime(sql`u.occurred_at`, sql`u.sale_id`, dir)}
    LIMIT ${probe}
  `.execute(db);
  return r.rows.map((row) => ({
    ...toSaleRow(row),
    customer_uuid: row.customer_uuid_bin ? binToUuid(row.customer_uuid_bin) : null,
    customer_name: row.customer_name,
  }));
}

/** Matching sales, counted no further than `cap + 1` ("1,000+"). */
export async function countSalesPage(q: SalesFeedQuery, cap: number): Promise<{ count: number; capped: boolean }> {
  const r = await sql<{ c: number | string }>`
    SELECT COUNT(*) AS c FROM (SELECT u.sale_id FROM (${salesBranches(q, null, cap + 1)}) u LIMIT ${cap + 1}) capped
  `.execute(db);
  const n = Number(r.rows[0]?.c ?? 0);
  return { count: Math.min(n, cap), capped: n > cap };
}

/** The first sale at or after `at` (idx_cs_time seek), for jump-to-date. */
export async function findFirstSaleAtOrAfter(at: Date): Promise<{ sale_id: number; occurred_at: Date } | null> {
  const r = await sql<{ sale_id: number | string; occurred_at: Date }>`
    SELECT cs.sale_id, cs.occurred_at FROM chestshop_sale cs
    WHERE cs.occurred_at >= ${at} ORDER BY cs.occurred_at, cs.sale_id LIMIT 1
  `.execute(db);
  const row = r.rows[0];
  return row ? { sale_id: Number(row.sale_id), occurred_at: row.occurred_at } : null;
}

// ── Live shops ────────────────────────────────────────────────────────────

export async function listShops(args: {
  itemKey: string | null;
  material: string | null;
  firmId: number | null;
  ownerUuid: string | null;
  buyable: boolean;
  direction?: 'buy' | 'sell';
  inStock: boolean;
  limit: number;
  offset: number;
}): Promise<MarketShopRow[]> {
  const conds: ReturnType<typeof sql>[] = [sql`s.active = 1`];
  if (args.itemKey) conds.push(sql`s.item_key = ${args.itemKey}`);
  if (args.material) conds.push(sql`s.material = ${args.material}`);
  if (args.firmId !== null) conds.push(sql`s.shop_firm_id = ${args.firmId}`);
  if (args.ownerUuid) conds.push(sql`s.shop_owner_uuid_bin = ${uuidToBin(args.ownerUuid)}`);
  if (args.direction === 'sell') conds.push(sql`s.sell_price IS NOT NULL`);
  else if (args.buyable || args.direction === 'buy') conds.push(sql`s.buy_price IS NOT NULL`);
  if (args.inStock) conds.push(sql`(s.is_admin_shop = 1 OR s.current_stock >= GREATEST(s.batch_qty, 1))`);
  const where = sql`WHERE ${sql.join(conds, sql` AND `)}`;

  const r = await sql<RawShop>`
    SELECT s.shop_id, s.world, s.sign_x, s.sign_y, s.sign_z, s.is_admin_shop AS admin_shop,
      s.shop_account_type, s.shop_firm_id, s.shop_owner_uuid_bin,
      COALESCE(f.display_name, fp.current_name, a.display_name) AS owner_name,
      s.material, s.item_key, s.item_name, s.item_custom,
      s.buy_price, s.sell_price, s.batch_qty, s.current_stock, s.estimated_capacity AS current_space, s.stock_at, s.last_seen, s.active
    FROM chestshop_shop s
    LEFT JOIN firm f ON f.firm_id = s.shop_firm_id
    LEFT JOIN accounts a ON a.account_id = s.shop_account_id
    LEFT JOIN economy_players fp ON fp.player_uuid_bin = s.shop_owner_uuid_bin
    ${where}
    ORDER BY ${args.direction === 'sell'
      ? sql`(s.sell_price / GREATEST(s.batch_qty, 1)) DESC`
      : sql`(s.current_stock IS NOT NULL AND s.current_stock < GREATEST(s.batch_qty, 1) AND s.is_admin_shop = 0), (s.buy_price IS NULL), (s.buy_price / GREATEST(s.batch_qty, 1)) ASC`},
      s.last_seen DESC, s.shop_id ASC
    LIMIT ${args.limit} OFFSET ${args.offset}
  `.execute(db);
  return r.rows.map(toShopRow);
}

export async function countShops(args: {
  itemKey: string | null;
  material: string | null;
  firmId: number | null;
  ownerUuid: string | null;
  buyable: boolean;
  direction?: 'buy' | 'sell';
  inStock: boolean;
}): Promise<number> {
  const conds: ReturnType<typeof sql>[] = [sql`s.active = 1`];
  if (args.itemKey) conds.push(sql`s.item_key = ${args.itemKey}`);
  if (args.material) conds.push(sql`s.material = ${args.material}`);
  if (args.firmId !== null) conds.push(sql`s.shop_firm_id = ${args.firmId}`);
  if (args.ownerUuid) conds.push(sql`s.shop_owner_uuid_bin = ${uuidToBin(args.ownerUuid)}`);
  if (args.direction === 'sell') conds.push(sql`s.sell_price IS NOT NULL`);
  else if (args.buyable || args.direction === 'buy') conds.push(sql`s.buy_price IS NOT NULL`);
  if (args.inStock) conds.push(sql`(s.is_admin_shop = 1 OR s.current_stock >= GREATEST(s.batch_qty, 1))`);
  const where = sql`WHERE ${sql.join(conds, sql` AND `)}`;
  const r = await sql<{ c: string | number }>`SELECT COUNT(*) AS c FROM chestshop_shop s ${where}`.execute(db);
  return Number(r.rows[0]?.c ?? 0);
}

// ── Internal converters ────────────────────────────────────────────────

interface RawMarketItem {
  item_key: string;
  material: string | null;
  item_name: string | null;
  item_custom: number;
  trade_count: string | number;
  total_quantity: string | number;
  total_volume: string;
}
function toMarketItemRow(r: RawMarketItem): MarketItemRow {
  return {
    item_key: r.item_key,
    material: r.material,
    item_name: r.item_name,
    item_custom: r.item_custom,
    trade_count: Number(r.trade_count),
    total_quantity: Number(r.total_quantity),
    total_volume: r.total_volume,
  };
}

interface RawSale {
  sale_id: number;
  txn_id: number;
  occurred_at: Date | null;
  direction: string;
  quantity: string | number;
  unit_price: string;
  total_price: string;
  tax_amount: string;
  material: string | null;
  item_key: string;
  item_name: string | null;
  item_custom: number;
  admin_shop: number;
  shop_account_type: string | null;
  shop_firm_id: number | null;
  shop_owner_uuid_bin: Buffer | null;
  owner_name: string | null;
  world: string | null;
  sign_x: number | null;
  sign_y: number | null;
  sign_z: number | null;
  shop_stock: number | null;
}
function toSaleRow(r: RawSale): MarketSaleRow {
  return {
    sale_id: r.sale_id,
    txn_id: r.txn_id,
    occurred_at: r.occurred_at,
    direction: r.direction,
    quantity: Number(r.quantity),
    unit_price: r.unit_price,
    total_price: r.total_price,
    tax_amount: r.tax_amount,
    material: r.material,
    item_key: r.item_key,
    item_name: r.item_name,
    item_custom: r.item_custom,
    admin_shop: r.admin_shop,
    shop_account_type: r.shop_account_type,
    shop_firm_id: r.shop_firm_id,
    shop_owner_uuid: r.shop_owner_uuid_bin ? binToUuid(r.shop_owner_uuid_bin) : null,
    owner_name: r.owner_name,
    world: r.world,
    sign_x: r.sign_x,
    sign_y: r.sign_y,
    sign_z: r.sign_z,
    shop_stock: r.shop_stock,
  };
}

interface RawShop {
  shop_id: number;
  world: string | null;
  sign_x: number;
  sign_y: number;
  sign_z: number;
  admin_shop: number;
  shop_account_type: string | null;
  shop_firm_id: number | null;
  shop_owner_uuid_bin: Buffer | null;
  owner_name: string | null;
  material: string | null;
  item_key: string;
  item_name: string | null;
  item_custom: number;
  buy_price: string | null;
  sell_price: string | null;
  batch_qty: number;
  current_stock: number | null;
  current_space: number | null;
  stock_at: Date | null;
  last_seen: Date | null;
  active: number;
}
function toShopRow(r: RawShop): MarketShopRow {
  return {
    shop_id: r.shop_id,
    world: r.world,
    sign_x: r.sign_x,
    sign_y: r.sign_y,
    sign_z: r.sign_z,
    admin_shop: r.admin_shop,
    shop_account_type: r.shop_account_type,
    shop_firm_id: r.shop_firm_id,
    shop_owner_uuid: r.shop_owner_uuid_bin ? binToUuid(r.shop_owner_uuid_bin) : null,
    owner_name: r.owner_name,
    material: r.material,
    item_key: r.item_key,
    item_name: r.item_name,
    item_custom: r.item_custom,
    buy_price: r.buy_price,
    sell_price: r.sell_price,
    batch_qty: r.batch_qty,
    current_stock: r.current_stock,
    current_space: r.current_space,
    stock_at: r.stock_at,
    last_seen: r.last_seen,
    active: r.active,
  };
}

// ── Rollup-backed market views (PAR-537) ─────────────────────────────────
//
// Read explorer_rollup_item_day through idx_erid_day (day) or its primary key
// (item_key, day, direction): bounded by the day range, never by sale history.
// Days are 'YYYY-MM-DD' UTC, inclusive. Callers check item_day coverage.

export interface ItemWindowRow {
  item_key: string;
  trades: number;
  qty: number;
  volume: string;
  /** Quantity-weighted average unit price over the window, DECIMAL(19,4) string; null without quantity. */
  avg_price: string | null;
}

/** Window totals per item. */
export async function selectItemWindow(from: string, to: string, limit: number, order: 'trades' | 'volume'): Promise<ItemWindowRow[]> {
  const r = await sql<{ item_key: string; trades: number | string; qty: number | string; volume: string; avg_price: string | null }>`
    SELECT item_key, SUM(trades) AS trades, SUM(qty) AS qty, SUM(volume) AS volume,
           CAST(SUM(volume) / NULLIF(SUM(qty), 0) AS DECIMAL(19,4)) AS avg_price
    FROM explorer_rollup_item_day
    WHERE day BETWEEN ${from} AND ${to}
    GROUP BY item_key
    ORDER BY ${order === 'volume' ? sql`SUM(volume)` : sql`SUM(trades)`} DESC, item_key
    LIMIT ${limit}
  `.execute(db);
  return r.rows.map((row) => ({ ...row, trades: Number(row.trades), qty: Number(row.qty) }));
}

export interface ItemMoverRow {
  item_key: string;
  trades: number;
  volume: string;
  /** Average unit price in the earlier and later window (DECIMAL(19,4) strings). */
  before_price: string;
  after_price: string;
}

/**
 * Average BUY-side unit price (what customers paid) in [prevFrom, prevTo]
 * against [from, to] for items bought at least `minTrades` times in each
 * window. SELL rows are left out so a change in the mix of the two sides is not
 * read as a price move. Ranked by the size of the move by the caller; the
 * database only aggregates.
 */
export async function selectItemMovers(prevFrom: string, prevTo: string, from: string, to: string, minTrades: number): Promise<ItemMoverRow[]> {
  const r = await sql<{ item_key: string; trades: number | string; volume: string; before_price: string; after_price: string }>`
    SELECT item_key,
           SUM(CASE WHEN day >= ${from} THEN trades ELSE 0 END) AS trades,
           SUM(CASE WHEN day >= ${from} THEN volume ELSE 0 END) AS volume,
           CAST(SUM(CASE WHEN day <= ${prevTo} THEN volume ELSE 0 END) / NULLIF(SUM(CASE WHEN day <= ${prevTo} THEN qty ELSE 0 END), 0) AS DECIMAL(19,4)) AS before_price,
           CAST(SUM(CASE WHEN day >= ${from} THEN volume ELSE 0 END) / NULLIF(SUM(CASE WHEN day >= ${from} THEN qty ELSE 0 END), 0) AS DECIMAL(19,4)) AS after_price
    FROM explorer_rollup_item_day
    WHERE day BETWEEN ${prevFrom} AND ${to} AND direction = 'BUY'
    GROUP BY item_key
    HAVING SUM(CASE WHEN day <= ${prevTo} THEN trades ELSE 0 END) >= ${minTrades}
       AND SUM(CASE WHEN day >= ${from} THEN trades ELSE 0 END) >= ${minTrades}
       AND before_price > 0 AND after_price IS NOT NULL
  `.execute(db);
  return r.rows.map((row) => ({ ...row, trades: Number(row.trades) }));
}

export interface MarketDayRow { day: string; trades: number; qty: number; volume: string; items: number }

/** Market-wide totals per day (both directions). */
export async function selectMarketDays(from: string, to: string): Promise<MarketDayRow[]> {
  const r = await sql<{ day: string; trades: number | string; qty: number | string; volume: string; items: number | string }>`
    SELECT DATE_FORMAT(day, '%Y-%m-%d') AS day, SUM(trades) AS trades, SUM(qty) AS qty, SUM(volume) AS volume,
           COUNT(DISTINCT item_key) AS items
    FROM explorer_rollup_item_day
    WHERE day BETWEEN ${from} AND ${to}
    GROUP BY day
    ORDER BY day
  `.execute(db);
  return r.rows.map((row) => ({ day: row.day, trades: Number(row.trades), qty: Number(row.qty), volume: row.volume, items: Number(row.items) }));
}

/** Distinct items traded over a range. */
export async function countItemsTraded(from: string, to: string): Promise<number> {
  const r = await sql<{ c: number | string }>`
    SELECT COUNT(DISTINCT item_key) AS c FROM explorer_rollup_item_day WHERE day BETWEEN ${from} AND ${to}
  `.execute(db);
  return Number(r.rows[0]?.c ?? 0);
}

export interface ItemIdentityRow { item_key: string; item_name: string | null; material: string | null; item_custom: number }

/**
 * Display identity (name, material, custom flag) for item keys, from each
 * key's latest sale: one idx_cs_item (item_key, occurred_at) probe per key.
 */
export async function findItemIdentities(itemKeys: readonly string[]): Promise<ItemIdentityRow[]> {
  if (itemKeys.length === 0) return [];
  const r = await sql<ItemIdentityRow>`
    SELECT k.item_key, s.item_name, s.material, s.item_custom
    FROM (SELECT ${sql.join(itemKeys.map((key, i) => (i === 0 ? sql`${key} AS item_key` : sql`${key}`)), sql` UNION ALL SELECT `)}) k
    LEFT JOIN chestshop_sale s ON s.sale_id = (
      SELECT x.sale_id FROM chestshop_sale x WHERE x.item_key = k.item_key ORDER BY x.occurred_at DESC, x.sale_id DESC LIMIT 1
    )
  `.execute(db);
  return r.rows;
}

/** Newest shop signs (shop_id is assigned when a sign is first seen). */
export async function listNewestShops(limit: number): Promise<MarketShopRow[]> {
  const r = await sql<RawShop>`
    SELECT s.shop_id, s.world, s.sign_x, s.sign_y, s.sign_z, s.is_admin_shop AS admin_shop,
      s.shop_account_type, s.shop_firm_id, s.shop_owner_uuid_bin,
      COALESCE(f.display_name, fp.current_name, a.display_name) AS owner_name,
      s.material, s.item_key, s.item_name, s.item_custom,
      s.buy_price, s.sell_price, s.batch_qty, s.current_stock, s.estimated_capacity AS current_space, s.stock_at, s.last_seen, s.active
    FROM chestshop_shop s
    LEFT JOIN firm f ON f.firm_id = s.shop_firm_id
    LEFT JOIN accounts a ON a.account_id = s.shop_account_id
    LEFT JOIN economy_players fp ON fp.player_uuid_bin = s.shop_owner_uuid_bin
    WHERE s.active = 1 AND s.visible = 1
    ORDER BY s.shop_id DESC
    LIMIT ${limit}
  `.execute(db);
  return r.rows.map(toShopRow);
}

// ── Item catalogue (chip table over the item rollup) ──────────────────────

/**
 * A LIKE fragment for item-key text whose words may be separated by a space or
 * an underscore: "oak log" matches both "Oak Log" and "OAK_LOG". Each word is
 * escaped; the gaps between words become the single-character `_` wildcard.
 */
export function itemKeyPattern(text: string): string {
  return text.trim().split(/[\s_]+/).filter(Boolean).map((w) => w.replace(/[\\%]/g, (c) => `\\${c}`)).join('_');
}

/** One row per item traded in [from, to]: the catalogue's base, bounded by the window. */
function catalogueWindow(from: string, to: string) {
  return sql`(
    SELECT item_key, SUM(trades) AS trades, SUM(qty) AS qty, SUM(volume) AS volume,
           CAST(SUM(volume) / NULLIF(SUM(qty), 0) AS DECIMAL(19,4)) AS avg_price
    FROM explorer_rollup_item_day
    WHERE day BETWEEN ${from} AND ${to}
    GROUP BY item_key
  ) c`;
}

export const itemsColumnMap = defineColumnMap({
  table: itemsTable,
  filters: {
    trades: { column: sql`c.trades` },
    volume: { column: sql`c.volume` },
    price: { column: sql`c.avg_price` },
  },
  sorts: { name: sql`c.item_key`, trades: sql`c.trades`, volume: sql`c.volume`, price: sql`c.avg_price` },
  tiebreak: { column: sql`c.item_key`, dir: 'asc' },
  search: (q) => {
    // Item keys are the searchable identity. Vanilla keys are sign names with
    // spaces ("Oak Log"); custom ones often use underscores ("french_fries").
    const t = itemKeyPattern(q);
    return t ? sql<SqlBool>`c.item_key LIKE ${`%${t}%`}` : null;
  },
});

export async function listCatalogue(state: ItemsTableState, from: string, to: string, limit: number, offset: number): Promise<ItemWindowRow[]> {
  const c = compileTableState(state, itemsColumnMap);
  const r = await sql<{ item_key: string; trades: number | string; qty: number | string; volume: string; avg_price: string | null }>`
    SELECT c.item_key, c.trades, c.qty, c.volume, c.avg_price FROM ${catalogueWindow(from, to)} ${c.where} ${c.orderBy} LIMIT ${limit} OFFSET ${offset}
  `.execute(db);
  return r.rows.map((row) => ({ ...row, trades: Number(row.trades), qty: Number(row.qty) }));
}

export async function countCatalogue(state: ItemsTableState, from: string, to: string): Promise<number> {
  const c = compileTableState(state, itemsColumnMap);
  const r = await sql<{ n: number | string }>`SELECT COUNT(*) AS n FROM ${catalogueWindow(from, to)} ${c.where}`.execute(db);
  return Number(r.rows[0]?.n ?? 0);
}

// ── Shop finder (chip table over chestshop_shop) ──────────────────────────

/** The compared side of the sign, per item. */
function unitPrice(state: ShopsTableState) {
  return sellSide(state) ? sql`(s.sell_price / GREATEST(s.batch_qty, 1))` : sql`(s.buy_price / GREATEST(s.batch_qty, 1))`;
}
function sellSide(state: ShopsTableState): boolean {
  const d = state.filters.find((f) => f.field === 'direction');
  return !!d && d.values.length === 1 && d.values[0] === 'sell';
}

/**
 * chestshop_shop is about 51k rows. Item filters use idx_shop_item; the rest
 * are evaluated over the active shops, which bounds every query by the shop
 * table, never by sale history.
 */
function shopsColumnMap(state: ShopsTableState) {
  return defineColumnMap({
    table: shopsTable,
    filters: {
      item: { column: sql`s.item_key` },
      // The side is applied separately (it decides the price column); here it
      // only requires a price on that side.
      direction: { compile: () => (sellSide(state) ? sql<SqlBool>`s.sell_price IS NOT NULL` : sql<SqlBool>`s.buy_price IS NOT NULL`) },
      price: { column: unitPrice(state) },
      inStock: { compile: (f) => (f.values[0] === 'true'
        ? sql<SqlBool>`(s.is_admin_shop = 1 OR s.current_stock >= GREATEST(s.batch_qty, 1))`
        : sql<SqlBool>`(s.is_admin_shop = 0 AND (s.current_stock IS NULL OR s.current_stock < GREATEST(s.batch_qty, 1)))`) },
      owner: {
        compile: (f) => {
          const parts = f.values.map((v) => v === 'admin' ? sql<SqlBool>`s.is_admin_shop = 1`
            : v === 'firm' ? sql<SqlBool>`(s.is_admin_shop = 0 AND s.shop_firm_id IS NOT NULL)`
              : sql<SqlBool>`(s.is_admin_shop = 0 AND s.shop_firm_id IS NULL)`);
          return parts.length ? sql<SqlBool>`(${sql.join(parts, sql` OR `)})` : null;
        },
      },
      world: { column: sql`s.world` },
    },
    sorts: { price: unitPrice(state), stock: sql`s.current_stock`, seen: sql`s.last_seen` },
    tiebreak: { column: sql`s.shop_id`, dir: 'asc' },
    search: (q) => {
      const like = likeContains(q.trim());
      return sql<SqlBool>`(s.item_name LIKE ${like} OR s.material LIKE ${like})`;
    },
  });
}

function shopsWhere(state: ShopsTableState) {
  const c = compileTableState(state, shopsColumnMap(state));
  const conds = [sql<SqlBool>`s.active = 1`, sql<SqlBool>`s.visible = 1`, ...c.conditions];
  if (!state.filters.some((f) => f.field === 'direction')) conds.push(sql<SqlBool>`s.buy_price IS NOT NULL`);
  return { where: sql`WHERE ${sql.join(conds, sql` AND `)}`, orderBy: c.orderBy };
}

export async function listShopDirectory(state: ShopsTableState, limit: number, offset: number): Promise<MarketShopRow[]> {
  const { where, orderBy } = shopsWhere(state);
  const r = await sql<RawShop>`
    SELECT s.shop_id, s.world, s.sign_x, s.sign_y, s.sign_z, s.is_admin_shop AS admin_shop,
      s.shop_account_type, s.shop_firm_id, s.shop_owner_uuid_bin,
      COALESCE(f.display_name, fp.current_name, a.display_name) AS owner_name,
      s.material, s.item_key, s.item_name, s.item_custom,
      s.buy_price, s.sell_price, s.batch_qty, s.current_stock, s.estimated_capacity AS current_space, s.stock_at, s.last_seen, s.active
    FROM chestshop_shop s
    LEFT JOIN firm f ON f.firm_id = s.shop_firm_id
    LEFT JOIN accounts a ON a.account_id = s.shop_account_id
    LEFT JOIN economy_players fp ON fp.player_uuid_bin = s.shop_owner_uuid_bin
    ${where}
    ${orderBy}
    LIMIT ${limit} OFFSET ${offset}
  `.execute(db);
  return r.rows.map(toShopRow);
}

export async function countShopDirectory(state: ShopsTableState): Promise<number> {
  const { where } = shopsWhere(state);
  const r = await sql<{ c: number | string }>`SELECT COUNT(*) AS c FROM chestshop_shop s ${where}`.execute(db);
  return Number(r.rows[0]?.c ?? 0);
}

/** Item keys starting with `prefix` among live shops (idx_shop_item range). */
export async function findShopItemsByPrefix(prefix: string, limit: number): Promise<{ item_key: string; item_name: string }[]> {
  const t = itemKeyPattern(prefix);
  const r = await sql<{ item_key: string; item_name: string }>`
    SELECT s.item_key, MAX(s.item_name) AS item_name FROM chestshop_shop s
    WHERE s.item_key LIKE ${`${t}%`} AND s.active = 1
    GROUP BY s.item_key ORDER BY s.item_key LIMIT ${limit}
  `.execute(db);
  return r.rows;
}
