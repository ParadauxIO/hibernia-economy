// Reads and writes treasury_wrapped, the only table this tool changes.
import { createHash } from 'node:crypto';

const sleep = (ms) => (ms > 0 ? new Promise((resolve) => setTimeout(resolve, ms)) : Promise.resolve());

function* chunks(items, size) {
  for (let i = 0; i < items.length; i += size) yield items.slice(i, i + size);
}

/**
 * A stored document as the text that was written. A driver that parses JSON
 * columns on its own would break the comparisons below, so that is refused
 * rather than papered over: connect through source.mjs.
 */
function text(value) {
  if (value !== null && typeof value !== 'string') throw new Error('treasury_wrapped was read with a connection that parses JSON columns; use connect() from lib/source.mjs.');
  return value;
}

/** Tells an unchanged row from a changed one without fetching every recap back. */
export const digestOf = (facts, recap) => createHash('md5').update(facts).update(recap).digest('hex');

/** What an edition holds now: uuid → { digest, captions (as stored, or null), opened, excluded }. */
export async function existingRows(connection, edition) {
  const [rows] = await connection.query(
    `SELECT LOWER(HEX(player_uuid_bin)) AS uuid, MD5(CONCAT(facts, recap)) AS digest, captions, opened_at IS NOT NULL AS opened,
            JSON_EXTRACT(facts, '$.excluded') IS NOT NULL AS excluded
       FROM treasury_wrapped WHERE edition = ?`,
    [edition]);
  return new Map(rows.map((row) => [row.uuid, { digest: row.digest, captions: text(row.captions), opened: Number(row.opened) === 1, excluded: Number(row.excluded) === 1 }]));
}

/**
 * Inserts new recaps and rewrites changed ones. `opened_at` is never in the
 * statement, so a player who has opened their recap stays opened.
 *
 * @param rows  [{ uuid, accountId, facts, captions, recap }], the three documents as JSON text (captions may be null)
 */
export async function writeRows(connection, edition, rows, { batch = 50, pauseMs = 0, progress = () => {} } = {}) {
  let done = 0;
  for (const part of chunks(rows, batch)) {
    await connection.query(
      `INSERT INTO treasury_wrapped (player_uuid_bin, edition, account_id, facts, captions, recap, built_at)
       VALUES ${part.map(() => '(UNHEX(?), ?, ?, ?, ?, ?, CURRENT_TIMESTAMP(3))').join(', ')}
       ON DUPLICATE KEY UPDATE account_id = VALUES(account_id), facts = VALUES(facts), captions = VALUES(captions),
                               recap = VALUES(recap), built_at = VALUES(built_at)`,
      part.flatMap((row) => [row.uuid, edition, row.accountId, row.facts, row.captions, row.recap]));
    progress('recaps written', done += part.length, rows.length);
    await sleep(pauseMs);
  }
}

/** Removes recaps of players who are no longer in the edition. */
export async function deleteRows(connection, edition, uuids, { batch = 500 } = {}) {
  for (const part of chunks(uuids, batch)) {
    await connection.query(
      `DELETE FROM treasury_wrapped WHERE edition = ? AND player_uuid_bin IN (${part.map(() => 'UNHEX(?)').join(', ')})`,
      [edition, ...part]);
  }
}

/**
 * Stores one player's closing lines, with the recap rendered from them when
 * there is one. Nothing is written if the player's figures have changed since
 * they were read, so a build running at the same time is never overwritten with
 * a recap made from older figures.
 *
 * @param change  { factsDigest, captions, recap }: the documents as JSON text; leave recap out to keep the stored one
 * @returns whether the row was updated
 */
export async function writeCaptions(connection, edition, uuid, { factsDigest, captions, recap = null }) {
  const [result] = await connection.query(
    `UPDATE treasury_wrapped
        SET captions = ?, recap = COALESCE(?, recap), built_at = IF(? IS NULL, built_at, CURRENT_TIMESTAMP(3))
      WHERE edition = ? AND player_uuid_bin = UNHEX(?) AND MD5(facts) = ?`,
    [captions, recap, recap, edition, uuid, factsDigest]);
  return result.affectedRows === 1;
}

/** The newest edition in the table, or null when it is empty. */
export async function latestEdition(connection) {
  const [rows] = await connection.query('SELECT MAX(edition) AS edition FROM treasury_wrapped');
  return rows[0].edition === null ? null : Number(rows[0].edition);
}

/** The stored documents of an edition, a page at a time, for the captions step. */
export async function* storedRecaps(connection, edition, { page = 500, onlyWithoutCaptions = false } = {}) {
  let after = '';
  for (;;) {
    const [rows] = await connection.query(
      `SELECT LOWER(HEX(player_uuid_bin)) AS uuid, facts, MD5(facts) AS facts_digest, captions
         FROM treasury_wrapped
        WHERE edition = ? AND player_uuid_bin > UNHEX(?) ${onlyWithoutCaptions ? 'AND captions IS NULL' : ''}
        ORDER BY player_uuid_bin LIMIT ?`,
      [edition, after, page]);
    if (!rows.length) return;
    for (const row of rows) yield { uuid: row.uuid, facts: text(row.facts), factsDigest: row.facts_digest, captions: text(row.captions) };
    after = rows.at(-1).uuid;
  }
}

/** One player's stored row by name or UUID, in the newest edition unless one is given. */
export async function findRecap(connection, who, edition) {
  const hex = who.replace(/-/g, '').toLowerCase();
  const byUuid = /^[0-9a-f]{32}$/.test(hex);
  const [rows] = await connection.query(
    `SELECT LOWER(HEX(w.player_uuid_bin)) AS uuid, w.edition, w.facts, w.captions, w.recap, w.built_at, w.opened_at
       FROM treasury_wrapped w
      WHERE w.player_uuid_bin = ${byUuid ? 'UNHEX(?)' : '(SELECT player_uuid_bin FROM economy_players WHERE name_lower = LOWER(?))'}
        AND w.edition = COALESCE(?, (SELECT MAX(edition) FROM treasury_wrapped))`,
    [byUuid ? hex : who, edition ?? null]);
  if (!rows.length) return null;
  const [row] = rows;
  return {
    uuid: row.uuid, edition: Number(row.edition), facts: text(row.facts), captions: text(row.captions), recap: text(row.recap),
    builtAt: row.built_at, openedAt: row.opened_at,
  };
}

/** Counts for `status`, one row per edition. */
export async function editionSummary(connection) {
  const [rows] = await connection.query(
    `SELECT edition, COUNT(*) AS recaps, SUM(captions IS NOT NULL) AS with_captions, SUM(opened_at IS NOT NULL) AS opened,
            MIN(built_at) AS first_built, MAX(built_at) AS last_built
       FROM treasury_wrapped GROUP BY edition ORDER BY edition`);
  return rows.map((row) => ({
    edition: Number(row.edition), recaps: Number(row.recaps), withCaptions: Number(row.with_captions), opened: Number(row.opened),
    firstBuilt: row.first_built, lastBuilt: row.last_built,
  }));
}
