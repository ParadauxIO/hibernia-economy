// Daily flows staff reversed, left out of a recap on the operator's say-so. The
// list is a local file passed with --exclude and is never part of the repository.
// Nothing here ever prints a reason: the file is the operator's own record.
import { isIsoDay } from './format.mjs';

const KEYS = new Set(['account', 'day', 'plugin', 'reason']);

/** The key a rollup row is matched on: account, day and plugin. */
export const exclusionKey = (account, day, plugin) => `${account}|${day}|${plugin}`;

/**
 * Checks the text of an exclusion file strictly.
 *
 * @returns [{ account, day, plugin }]; the reason is checked and then dropped
 * @throws an Error whose message never quotes the file's contents
 */
export function parseExclusions(text) {
  let list;
  try {
    list = JSON.parse(text);
  } catch {
    throw new Error('is not valid JSON.');
  }
  if (!Array.isArray(list)) throw new Error('must be a JSON array of { account, day, plugin } entries.');
  const seen = new Set();
  return list.map((entry, index) => {
    const at = `entry ${index + 1}`;
    if (entry === null || typeof entry !== 'object' || Array.isArray(entry)) throw new Error(`${at} must be an object.`);
    const unknown = Object.keys(entry).filter((key) => !KEYS.has(key));
    if (unknown.length) throw new Error(`${at} has a key that is not allowed: ${JSON.stringify(unknown[0])}.`);
    if (!Number.isSafeInteger(entry.account) || entry.account <= 0) throw new Error(`${at}: account must be a whole account id.`);
    if (typeof entry.day !== 'string' || !isIsoDay(entry.day)) throw new Error(`${at}: day must be written as YYYY-MM-DD.`);
    if (typeof entry.plugin !== 'string' || entry.plugin.trim() === '') throw new Error(`${at}: plugin must be a non-empty string.`);
    if (entry.reason !== undefined && typeof entry.reason !== 'string') throw new Error(`${at}: reason must be text.`);
    const key = exclusionKey(entry.account, entry.day, entry.plugin);
    if (seen.has(key)) throw new Error(`${at} repeats an earlier entry.`);
    seen.add(key);
    return { account: entry.account, day: entry.day, plugin: entry.plugin };
  });
}

/** One line naming each entry that matched nothing, by position, account, day and plugin. Never the reason. */
export function unmatchedProblem(exclusions, matched) {
  const lines = exclusions
    .map((entry, index) => [entry, index])
    .filter(([, index]) => !matched[index])
    .map(([entry, index]) => `  entry ${index + 1}: account ${entry.account}, day ${entry.day}, plugin ${JSON.stringify(entry.plugin)}`);
  if (!lines.length) return null;
  return `${lines.length === 1 ? 'An --exclude entry matched' : `${lines.length} --exclude entries matched`} no daily flow in the season, `
    + `or the account is not among the players, so nothing was written. Check for a typo:\n${lines.join('\n')}`;
}
