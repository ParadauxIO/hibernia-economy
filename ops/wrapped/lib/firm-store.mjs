// Reads and writes business_wrapped, the only table the firm side of this tool
// changes. business_wrapped_opened is the plugin's: it is read here to say how
// many readers a rewrite would affect, and never written.

const sleep = (ms) => (ms > 0 ? new Promise((resolve) => setTimeout(resolve, ms)) : Promise.resolve());

function* chunks(items, size) {
  for (let i = 0; i < items.length; i += size) yield items.slice(i, i + size);
}

function text(value) {
  if (value !== null && typeof value !== 'string') throw new Error('business_wrapped was read with a connection that parses JSON columns; use connect() from lib/source.mjs.');
  return value;
}

/** Tells an unchanged row from a changed one without fetching every recap back. Same as the players' digest. */
export { digestOf } from './store.mjs';

/** What an edition holds now: firm id → { digest, captions (as stored, or null), opened, excluded }. */
export async function existingFirmRows(connection, edition) {
  const [rows] = await connection.query(
    `SELECT w.firm_id, MD5(CONCAT(w.facts, w.recap)) AS digest, w.captions,
            EXISTS (SELECT 1 FROM business_wrapped_opened o WHERE o.firm_id = w.firm_id AND o.edition = w.edition) AS opened,
            JSON_EXTRACT(w.facts, '$.excluded') IS NOT NULL AS excluded
       FROM business_wrapped w WHERE w.edition = ?`,
    [edition]);
  return new Map(rows.map((row) => [Number(row.firm_id), { digest: row.digest, captions: text(row.captions), opened: Number(row.opened) === 1, excluded: Number(row.excluded) === 1 }]));
}

/** Inserts new recaps and rewrites changed ones. @param rows [{ firmId, facts, captions, recap }] as JSON text */
export async function writeFirmRows(connection, edition, rows, { batch = 50, pauseMs = 0, progress = () => {} } = {}) {
  let done = 0;
  for (const part of chunks(rows, batch)) {
    await connection.query(
      `INSERT INTO business_wrapped (firm_id, edition, facts, captions, recap, built_at)
       VALUES ${part.map(() => '(?, ?, ?, ?, ?, CURRENT_TIMESTAMP(3))').join(', ')}
       ON DUPLICATE KEY UPDATE facts = VALUES(facts), captions = VALUES(captions), recap = VALUES(recap), built_at = VALUES(built_at)`,
      part.flatMap((row) => [row.firmId, edition, row.facts, row.captions, row.recap]));
    progress('recaps written', done += part.length, rows.length);
    await sleep(pauseMs);
  }
}

/** Removes recaps of firms that are no longer in the edition. */
export async function deleteFirmRows(connection, edition, firmIds, { batch = 500 } = {}) {
  for (const part of chunks(firmIds, batch)) {
    await connection.query(`DELETE FROM business_wrapped WHERE edition = ? AND firm_id IN (${part.map(() => '?').join(', ')})`, [edition, ...part]);
  }
}

/** Stores one firm's closing lines; nothing is written if its figures changed since they were read. */
export async function writeFirmCaptions(connection, edition, firmId, { factsDigest, captions, recap = null }) {
  const [result] = await connection.query(
    `UPDATE business_wrapped
        SET captions = ?, recap = COALESCE(?, recap), built_at = IF(? IS NULL, built_at, CURRENT_TIMESTAMP(3))
      WHERE edition = ? AND firm_id = ? AND MD5(facts) = ?`,
    [captions, recap, recap, edition, firmId, factsDigest]);
  return result.affectedRows === 1;
}

export async function latestFirmEdition(connection) {
  const [rows] = await connection.query('SELECT MAX(edition) AS edition FROM business_wrapped');
  return rows[0].edition === null ? null : Number(rows[0].edition);
}

/** The stored documents of an edition, a page at a time, for the captions step. `uuid` holds the firm id, as for players. */
export async function* storedFirmRecaps(connection, edition, { page = 500, onlyWithoutCaptions = false } = {}) {
  let after = 0;
  for (;;) {
    const [rows] = await connection.query(
      `SELECT firm_id, facts, MD5(facts) AS facts_digest, captions
         FROM business_wrapped
        WHERE edition = ? AND firm_id > ? ${onlyWithoutCaptions ? 'AND captions IS NULL' : ''}
        ORDER BY firm_id LIMIT ?`,
      [edition, after, page]);
    if (!rows.length) return;
    for (const row of rows) yield { uuid: Number(row.firm_id), facts: text(row.facts), factsDigest: row.facts_digest, captions: text(row.captions) };
    after = Number(rows.at(-1).firm_id);
  }
}

/** One firm's stored row by name or id, in the newest edition unless one is given. Opened is how many readers have opened it. */
export async function findFirmRecap(connection, who, edition) {
  const byId = /^\d{1,10}$/.test(who);
  const [rows] = await connection.query(
    `SELECT w.firm_id, w.edition, w.facts, w.captions, w.recap, w.built_at,
            (SELECT COUNT(*) FROM business_wrapped_opened o WHERE o.firm_id = w.firm_id AND o.edition = w.edition) AS readers
       FROM business_wrapped w
      WHERE w.firm_id = ${byId ? '?' : '(SELECT firm_id FROM firm WHERE display_name = ?)'}
        AND w.edition = COALESCE(?, (SELECT MAX(edition) FROM business_wrapped))`,
    [byId ? Number(who) : who, edition ?? null]);
  if (!rows.length) return null;
  const [row] = rows;
  return {
    uuid: Number(row.firm_id), edition: Number(row.edition), facts: text(row.facts), captions: text(row.captions), recap: text(row.recap),
    builtAt: row.built_at, readers: Number(row.readers),
  };
}

export async function firmEditionSummary(connection) {
  const [rows] = await connection.query(
    `SELECT w.edition, COUNT(*) AS recaps, SUM(w.captions IS NOT NULL) AS with_captions, MAX(w.built_at) AS last_built,
            SUM((SELECT COUNT(*) FROM business_wrapped_opened o WHERE o.firm_id = w.firm_id AND o.edition = w.edition)) AS opened
       FROM business_wrapped w GROUP BY w.edition ORDER BY w.edition`);
  return rows.map((row) => ({
    edition: Number(row.edition), recaps: Number(row.recaps), withCaptions: Number(row.with_captions), opened: Number(row.opened), lastBuilt: row.last_built,
  }));
}
