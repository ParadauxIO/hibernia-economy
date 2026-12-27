// From figures to stored rows: renders each player's recap and works out which
// rows a build has to write. Pure, so a whole build can be rehearsed in a test.
import { linesToShow, namesIn } from './captions.mjs';
import { buildRecap } from './recap.mjs';
import { digestOf } from './store.mjs';
import { buildStory } from './story.mjs';

/** Stored closing lines as an object, or null when there are none or they cannot be read. */
export function parseStored(text) {
  if (typeof text !== 'string') return null;
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

/**
 * One player's recap from their figures and whatever closing lines are stored
 * for them. Stored lines are only used when they were written for exactly this
 * story and still pass every check; otherwise the fixed lines are shown.
 */
export function renderPlayer(facts, stored) {
  const story = buildStory(facts, facts.season);
  const names = namesIn(facts);
  const { shown, fresh, fromModel } = linesToShow(story, stored, names);
  return { story, names, fresh, fromModel, recap: buildRecap(story, shown, facts.season, { aiNote: true, fromModel }) };
}

/**
 * What a build would do to an edition.
 *
 * @param players   figures for everyone who gets a recap
 * @param existing  from existingRows: uuid → { digest, captions, opened, excluded }
 * @returns rows to write, uuids to remove, counts, every rendered recap for
 *          sampling, and `failures`: [{ uuid, reason }] for players whose recap
 *          could not be built
 */
export function planBuild(players, existing) {
  const rows = [];
  const rendered = [];
  const failures = [];
  const personas = new Map();
  const stats = {
    recaps: 0, full: 0, short: 0, created: 0, changed: 0, unchanged: 0, changedAfterOpening: 0,
    linesKept: 0, linesStale: 0, fromModel: 0,
  };
  const kept = new Set();
  for (const facts of players) {
    const before = existing.get(facts.uuid);
    kept.add(facts.uuid);
    if (before?.excluded && !facts.excluded) {
      // The stored recap left flows out and this one would put them back: almost certainly --exclude was forgotten.
      failures.push({ uuid: facts.uuid, reason: 'stored recap left flows out; run again with the same --exclude file' });
      continue;
    }
    let made;
    try {
      made = renderPlayer(facts, parseStored(before?.captions));
    } catch (error) {
      // One recap that cannot be built must not cost every other player theirs.
      // Whatever is stored for this player is left exactly as it is.
      failures.push({ uuid: facts.uuid, reason: String(error?.message ?? error) });
      continue;
    }
    const { story, fresh, fromModel, recap } = made;
    stats.recaps += 1;
    rendered.push({ uuid: facts.uuid, name: facts.name, txns: facts.txns, persona: story.who.title, recap });
    personas.set(story.who.title, (personas.get(story.who.title) ?? 0) + 1);
    stats[story.p.thin ? 'short' : 'full'] += 1;
    if (fromModel > 0) stats.fromModel += 1;

    // Lines written for a story that has since changed are dropped, which is what puts the player back in the queue for new ones.
    const captions = fresh ? before.captions : null;
    if (before?.captions) stats[fresh ? 'linesKept' : 'linesStale'] += 1;

    const factsJson = JSON.stringify(facts);
    const recapJson = JSON.stringify(recap);
    if (before && before.digest === digestOf(factsJson, recapJson) && before.captions === captions) {
      stats.unchanged += 1;
      continue;
    }
    stats[before ? 'changed' : 'created'] += 1;
    if (before?.opened) stats.changedAfterOpening += 1;
    rows.push({ uuid: facts.uuid, accountId: facts.accountId, facts: factsJson, captions, recap: recapJson });
  }
  const removed = [...existing.keys()].filter((uuid) => !kept.has(uuid));
  return {
    rows, removed, rendered, failures,
    stats: { ...stats, failed: failures.length, removed: removed.length, personas: [...personas.entries()].sort((a, b) => b[1] - a[1]) },
  };
}

/** `n` recaps spread from the busiest player to the quietest, so a sample shows both ends. */
export function sampleOf(rendered, n) {
  if (n <= 0 || !rendered.length) return [];
  const ordered = [...rendered].sort((a, b) => b.txns - a.txns || (a.uuid < b.uuid ? -1 : 1));
  if (n >= ordered.length) return ordered;
  if (n === 1) return [ordered[0]];
  return Array.from({ length: n }, (_, i) => ordered[Math.round((i * (ordered.length - 1)) / (n - 1))]);
}
