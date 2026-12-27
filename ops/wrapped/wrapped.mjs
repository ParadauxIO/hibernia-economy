#!/usr/bin/env node
// Treasury Wrapped: works out every eligible player's year-end recap from the
// economy database and stores it in treasury_wrapped, where /treasury wrapped
// reads it. See README.md in this directory for the runbook.
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { parseArgs as parseCli } from 'node:util';
import { parseExclusions, unmatchedProblem } from './lib/exclude.mjs';
import { FIRMS, PLAYERS, planBuild, renderFirm, renderPlayer, sampleOf } from './lib/build.mjs';
import {
  DEFAULT_MODEL, NO_USAGE, PRICES, SLOT_NAMES, addUsage, callModel, costOf, hashOf, mockAsk, namesIn, promptOf, requestBody, writeLines,
} from './lib/captions.mjs';
import { addDays, count, fromCents, hexToUuid, isIsoDay, money } from './lib/format.mjs';
import { buildFirmStory } from './lib/firm-story.mjs';
import { FIRM_FLAG, FIRM_TABLE, loadFirms, loadTeams, readFirmSeason } from './lib/firm-source.mjs';
import {
  deleteFirmRows, existingFirmRows, findFirmRecap, firmEditionSummary, latestFirmEdition, storedFirmRecaps, writeFirmCaptions, writeFirmRows,
} from './lib/firm-store.mjs';
import { recapProblem, recapToText } from './lib/recap.mjs';
import { FLAG, connect, flagState, loadCohort, readSeason, rollupCoverage, settleSeason, tableExists } from './lib/source.mjs';
import { deleteRows, editionSummary, existingRows, findRecap, latestEdition, storedRecaps, writeCaptions, writeRows } from './lib/store.mjs';
import { DEFAULT_FULL_STORY_DAYS, buildStory, seasonDays } from './lib/story.mjs';

export const USAGE = `Usage: node ops/wrapped/wrapped.mjs <command> [options]

Commands
  status             what is stored, whether the flag is on, and what a build would cover
  build              work out every eligible player's recap; writes only with --apply
  captions           have a language model write the closing lines; sends and writes only with --apply
  show <player>      print one player's stored recap; <player> is a name or a UUID

Business Wrapped: build, captions and show --firm work on firms' recaps (business_wrapped) instead of players'
  --firms                  build, captions: work on firms. A firm gets a recap if it is not archived and money moved on
                           one of its own accounts during the season. Writes are checked against ${FIRM_FLAG}, not ${FLAG}.
  show --firm <firm>       print one firm's stored recap; <firm> is its name or its id

Season (build, status)
  --until <YYYY-MM-DD>     last day of the season. Default: yesterday (UTC), the last complete day.
                           The edition is the year of this day.
  --from <YYYY-MM-DD>      first day. Default: 1 January of the edition, or the day the ledger starts if later.
  --eligible-days <n>      how recently a player must have been seen. Default 90.
  --full-story-days <n>    active days a player needs for the full recap. Default ${DEFAULT_FULL_STORY_DAYS}.

Writing (build, captions)
  --apply                  without it nothing is written and nothing is sent to a model
  --allow-enabled          write although ${FLAG} is switched on
  --allow-prune            build: remove more than a fifth of the edition's stored recaps
  --exclude <file>         build: a local JSON file of daily flows staff reversed, to leave out of the recaps:
                           [{ "account": <id>, "day": "YYYY-MM-DD", "plugin": "<key>", "reason": "<optional>" }].
                           Keep it outside the repository, and pass it on every later build of the edition.
                           An entry that matches nothing stops the build. Reasons are never printed.
  --pause-ms <n>           build: wait between statements. Default 50.

Closing lines (captions)
  --edition <year>         which stored edition. Default: the newest. Also for show.
  --model <id>             default ${DEFAULT_MODEL}
  --effort <level>         reasoning effort. Default low.
  --limit <n>              only the first n players that need lines
  --concurrency <n>        requests in flight at once. Default 4.
  --mock                   canned lines instead of a model: no key, nothing sent, nothing written

Output
  --sample <n>             print n examples: recaps for build, closing lines for captions
  --json                   show: print the stored documents instead of text

Environment: DB_HOST, DB_PORT, DB_NAME, DB_USERNAME, DB_PASSWORD; OPENAI_API_KEY for captions --apply.`;

const OPTIONS = {
  until: { type: 'string' }, from: { type: 'string' }, 'eligible-days': { type: 'string' }, 'full-story-days': { type: 'string' },
  apply: { type: 'boolean' }, 'allow-enabled': { type: 'boolean' }, 'allow-prune': { type: 'boolean' }, exclude: { type: 'string' }, 'pause-ms': { type: 'string' },
  edition: { type: 'string' }, model: { type: 'string' }, effort: { type: 'string' }, limit: { type: 'string' },
  concurrency: { type: 'string' }, mock: { type: 'boolean' }, sample: { type: 'string' }, json: { type: 'boolean' },
  firms: { type: 'boolean' }, firm: { type: 'string' },
  help: { type: 'boolean', short: 'h' },
};
const ALLOWED = {
  status: ['until', 'from', 'eligible-days', 'full-story-days'],
  build: ['until', 'from', 'eligible-days', 'full-story-days', 'apply', 'allow-enabled', 'allow-prune', 'exclude', 'pause-ms', 'sample', 'firms'],
  captions: ['edition', 'apply', 'allow-enabled', 'model', 'effort', 'limit', 'concurrency', 'mock', 'sample', 'firms'],
  show: ['edition', 'json', 'firm'],
};

function usage(message) {
  const error = new Error(message);
  error.usage = true;
  return error;
}

/** @param today  the current UTC day, so a test can fix it */
export function parseArgs(argv, today = new Date().toISOString().slice(0, 10)) {
  let parsed;
  try {
    parsed = parseCli({ args: argv, options: OPTIONS, allowPositionals: true, strict: true });
  } catch (error) {
    throw usage(error.message);
  }
  const { values, positionals } = parsed;
  if (values.help) return { command: 'help' };
  const [command, ...rest] = positionals;
  if (!command) throw usage('A command is required: status, build, captions or show.');
  if (!Object.hasOwn(ALLOWED, command)) throw usage(`Unknown command: ${command}`);
  const stray = Object.keys(values).filter((name) => !ALLOWED[command].includes(name));
  if (stray.length) throw usage(`--${stray[0]} does not apply to ${command}.`);
  if (command === 'show' && values.firm !== undefined) {
    if (rest.length) throw usage('show --firm takes the firm as its value: show --firm <name or id>.');
    if (!values.firm.trim()) throw usage('--firm needs a firm name or id.');
  } else if (rest.length !== (command === 'show' ? 1 : 0)) throw usage(command === 'show' ? 'show takes one player: a name or a UUID, or --firm <firm>.' : `${command} takes no arguments.`);

  const whole = (name, min, max, fallback) => {
    const text = values[name];
    if (text === undefined) return fallback;
    if (!/^\d{1,9}$/.test(text) || Number(text) < min || Number(text) > max) throw usage(`--${name} must be a whole number from ${min} to ${max}.`);
    return Number(text);
  };
  const day = (name) => {
    if (values[name] !== undefined && !isIsoDay(values[name])) throw usage(`--${name} must be a day written as YYYY-MM-DD.`);
    return values[name];
  };

  const options = { command };
  if (command === 'status' || command === 'build') {
    const yesterday = addDays(today, -1);
    options.until = day('until') ?? yesterday;
    if (options.until > yesterday) throw usage(`--until must be a complete day: ${yesterday} (yesterday, UTC) or earlier.`);
    options.from = day('from') ?? `${options.until.slice(0, 4)}-01-01`;
    if (options.from > options.until) throw usage('--from must not be after --until.');
    if (options.from.slice(0, 4) !== options.until.slice(0, 4)) throw usage('--from and --until must be in the same year: an edition is one calendar year.');
    options.eligibleDays = whole('eligible-days', 1, 3660, 90);
    options.fullStoryDays = whole('full-story-days', 1, 366, DEFAULT_FULL_STORY_DAYS);
  }
  if (command === 'build' || command === 'captions') {
    if (values.firms) options.firms = true;
    options.apply = Boolean(values.apply);
    options.allowEnabled = Boolean(values['allow-enabled']);
    options.sample = whole('sample', 0, 50, 0);
  }
  if (command === 'build') {
    options.allowPrune = Boolean(values['allow-prune']);
    options.pauseMs = whole('pause-ms', 0, 60_000, 50);
    if (values.exclude !== undefined) {
      let text;
      try {
        text = readFileSync(values.exclude, 'utf8');
      } catch (error) {
        throw usage(`--exclude: the file cannot be read (${error.code ?? 'error'}).`);
      }
      try {
        options.exclusions = parseExclusions(text);
      } catch (error) {
        throw usage(`--exclude: the file ${error.message}`);
      }
    }
  }
  if (command === 'captions' || command === 'show') options.edition = whole('edition', 2000, 2155, null);
  if (command === 'captions') {
    options.model = values.model ?? DEFAULT_MODEL;
    options.effort = values.effort ?? 'low';
    if (!/^[a-z0-9][a-z0-9._-]{0,63}$/i.test(options.model) || !/^[a-z]{1,16}$/.test(options.effort)) throw usage('--model or --effort is not a plausible value.');
    options.limit = whole('limit', 1, 1_000_000, null);
    options.concurrency = whole('concurrency', 1, 16, 4);
    options.mock = Boolean(values.mock);
    if (options.mock && options.apply) throw usage('A mock run never writes: use --mock or --apply, not both.');
  }
  if (command === 'show') {
    if (values.firm !== undefined) {
      options.firm = values.firm.trim();
      options.firms = true;
    } else [options.player] = rest;
    options.json = Boolean(values.json);
  }
  return options;
}

const NO_TABLE = 'The treasury_wrapped table is missing from this database: migration V68 has not been applied to it yet.';
const NO_FIRM_TABLE = `The ${FIRM_TABLE} table is missing from this database: migration V78 has not been applied to it yet.`;
const FLAG_ON = `The ${FLAG} flag is switched on, so players can already open their recaps and writing now changes what they see. Pass --allow-enabled if that is intended.`;
const FIRM_FLAG_ON = `The ${FIRM_FLAG} flag is switched on, so the people who work at a firm can already open its recap and writing now changes what they see. Pass --allow-enabled if that is intended.`;

/** What differs between the two editions of the script: tables, flags, wording and the functions that touch them. */
const TARGETS = {
  players: {
    table: 'treasury_wrapped', noTable: NO_TABLE, flag: FLAG, flagOn: FLAG_ON,
    existing: existingRows, write: writeRows, remove: deleteRows, kind: PLAYERS, story: buildStory,
    latest: latestEdition, stored: storedRecaps, writeCaptions,
  },
  firms: {
    table: FIRM_TABLE, noTable: NO_FIRM_TABLE, flag: FIRM_FLAG, flagOn: FIRM_FLAG_ON,
    existing: existingFirmRows, write: writeFirmRows, remove: deleteFirmRows, kind: FIRMS, story: buildFirmStory,
    latest: latestFirmEdition, stored: storedFirmRecaps, writeCaptions: writeFirmCaptions,
  },
};
const targetOf = (options) => (options.firms ? TARGETS.firms : TARGETS.players);
const idOf = (target, id) => (target === TARGETS.firms ? `firm ${id}` : hexToUuid(id));

/**
 * Driver messages can carry connection details, so a database failure is
 * reported by its code and by what the script was doing, never by its message.
 */
async function during(what, work) {
  try {
    return await work();
  } catch (error) {
    if (typeof error?.code === 'string' && !error.code.startsWith('ERR_')) throw new Error(`Database error (${error.code}) while ${what}.`);
    throw error;
  }
}

function seasonOf(options, coverage) {
  const { from } = settleSeason({ from: options.from, until: options.until }, coverage);
  // The key order is fixed: this object is stored with every player's figures.
  return { edition: Number(options.until.slice(0, 4)), from, until: options.until, eligibleDays: options.eligibleDays, fullStoryDays: options.fullStoryDays };
}

/** "$1,234.56": the one place cents matter, because the operator checks it against the list. */
const dollarsAndCents = (cents) => `$${(cents / 100).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;

const elapsed = (since) => {
  const seconds = Math.round((Date.now() - since) / 1000);
  return seconds >= 60 ? `${Math.floor(seconds / 60)}m ${seconds % 60}s` : `${seconds}s`;
};

/** Says where a long phase has got to: when it finishes, and every `everyMs` until then. */
function progressTo(say, everyMs = 5000) {
  let last = Date.now();
  return (label, done, total) => {
    if (done !== total && Date.now() - last < everyMs) return;
    last = Date.now();
    say(`  ${label}: ${count(done)} of ${count(total)}`);
  };
}

// ── status ────────────────────────────────────────────────────────────────

export async function runStatus(connection, options, say = console.log) {
  const players = await runPlayerStatus(connection, options, say);
  return { ...players, business: await runFirmStatus(connection, say) };
}

async function runFirmStatus(connection, say) {
  const present = await during('checking for the business table', () => tableExists(connection, FIRM_TABLE));
  say(`Table ${FIRM_TABLE}: ${present ? 'present' : 'missing (migration V78 has not been applied)'}`);
  const flag = await during('reading the business flag', () => flagState(connection, FIRM_FLAG));
  say(`Flag ${FIRM_FLAG}: ${!flag.registered ? 'not registered' : flag.enabled ? 'ON (the people who work at a firm can open its recap)' : 'off'}`);
  if (!present) return { present, flag, editions: [] };
  const editions = await during('counting stored firm recaps', () => firmEditionSummary(connection));
  if (!editions.length) say('No firm recaps are stored yet.');
  for (const e of editions) {
    say(`Edition ${e.edition}: ${count(e.recaps)} firm recaps, ${count(e.withCaptions)} with closing lines stored, opened by ${count(e.opened)} readers. Last change ${e.lastBuilt} UTC.`);
  }
  return { present, flag, editions };
}

async function runPlayerStatus(connection, options, say) {
  const present = await during('checking for the table', () => tableExists(connection));
  say(`Table treasury_wrapped: ${present ? 'present' : 'missing (migration V68 has not been applied)'}`);
  const flag = await during('reading the flag', () => flagState(connection));
  say(`Flag ${FLAG}: ${!flag.registered ? 'not registered' : flag.enabled ? 'ON (players can open their recaps)' : 'off'}`);
  const coverage = await during('reading rollup coverage', () => rollupCoverage(connection));
  for (const [job, covered] of coverage) say(`Rollup ${job}: ${covered.from} to ${covered.to}${covered.complete ? ', history complete' : ', still backfilling'}`);
  try {
    const season = seasonOf(options, coverage);
    say(`A build now would make edition ${season.edition} from ${season.from} to ${season.until} (${count(seasonDays(season))} days).`);
  } catch (error) {
    say(`A build cannot run yet: ${error.message}`);
  }
  if (!present) return { present, flag, editions: [] };
  const editions = await during('counting stored recaps', () => editionSummary(connection));
  if (!editions.length) say('No recaps are stored yet.');
  for (const e of editions) {
    say(`Edition ${e.edition}: ${count(e.recaps)} recaps, ${count(e.withCaptions)} with closing lines stored, ${count(e.opened)} opened. Last change ${e.lastBuilt} UTC.`);
  }
  return { present, flag, editions };
}

// ── build ─────────────────────────────────────────────────────────────────

/** @param deps.plan  planBuild, or a test's stand-in for it */
export async function runBuild(connection, options, say = console.log, deps = {}) {
  const target = targetOf(options);
  const firms = target === TARGETS.firms;
  if (!(await during('checking for the table', () => tableExists(connection, target.table)))) throw new Error(target.noTable);
  const flag = await during('reading the flag', () => flagState(connection, target.flag));
  if (options.apply && flag.enabled && !options.allowEnabled) throw new Error(target.flagOn);

  const season = seasonOf(options, await during('reading rollup coverage', () => rollupCoverage(connection)));
  say(`Edition ${season.edition}: ${season.from} to ${season.until} (${count(seasonDays(season))} days).`);
  if (season.from !== options.from) say(`The ledger starts on ${season.from}, so the season starts there and not on ${options.from}.`);

  const started = Date.now();
  const loaded = firms
    ? await during('reading the firms', async () => {
      const list = await loadFirms(connection, season);
      await loadTeams(connection, list, season, { pauseMs: options.pauseMs });
      return { cohort: list, unnamed: 0 };
    })
    : await during('reading the players', () => loadCohort(connection, season));
  const { cohort, unnamed } = loaded;
  say(firms
    ? `${count(cohort.length)} firms that are not archived had an account linked to them during the season.`
    : `${count(cohort.length)} players with a personal account were seen in the last ${count(season.eligibleDays)} days.`);
  if (unnamed) {
    say(`${count(unnamed)} further ${unnamed === 1 ? 'player has' : 'players have'} no name on record and ${unnamed === 1 ? 'is' : 'are'} left out: `
      + 'nobody logged in on those accounts after their player row was created, so the date on it is not a visit.');
  }
  const exclusions = options.exclusions ?? [];
  const read = cohort.length
    ? await during('reading the season', () => (firms ? readFirmSeason : readSeason)(connection, season, cohort, { pauseMs: options.pauseMs, progress: progressTo(say), exclusions }))
    : { players: [], firms: [], unknownPlugins: new Map(), excluded: { matched: exclusions.map(() => false) } };
  const { unknownPlugins, excluded } = read;
  const players = firms ? read.firms : read.players;
  say(`Read the season in ${elapsed(started)}.`);
  if (exclusions.length) {
    // An entry that matched nothing is almost certainly a typo, and the recaps would be wrong without saying so.
    const problem = unmatchedProblem(exclusions, excluded.matched);
    if (problem) throw new Error(problem);
    say(`Left out ${count(excluded.flows)} ${excluded.flows === 1 ? 'flow' : 'flows'} for ${count(excluded.players)} ${firms ? (excluded.players === 1 ? 'firm' : 'firms') : (excluded.players === 1 ? 'player' : 'players')} (--exclude): `
      + `${dollarsAndCents(excluded.inCents)} in, ${dollarsAndCents(excluded.outCents)} out, ${count(excluded.txns)} transactions.`);
  }

  const existing = await during('reading the stored recaps', () => target.existing(connection, season.edition));
  const plan = (deps.plan ?? planBuild)(players, existing, target.kind);
  const { stats } = plan;

  say('');
  say(`Recaps: ${count(stats.recaps)} (${count(stats.full)} full, ${count(stats.short)} short). `
    + `${count(cohort.length - players.length)} eligible ${firms ? 'firms' : 'players'} moved no money this season and get none.`);
  if (stats.failed) {
    say(`${count(stats.failed)} ${stats.failed === 1 ? 'recap' : 'recaps'} could not be built. Each is skipped, and anything already stored for that ${firms ? 'firm' : 'player'} is left as it is:`);
    for (const failure of plan.failures.slice(0, 10)) say(`  ${idOf(target, failure.uuid)}: ${failure.reason}`);
    if (stats.failed > 10) say(`  and ${count(stats.failed - 10)} more`);
  }
  if (stats.personas.length) say(`Personas: ${stats.personas.map(([title, n]) => `${title} ${count(n)}`).join(', ')}.`);
  if (stats.linesKept || stats.linesStale) {
    say(`Closing lines: ${count(stats.linesKept)} ${firms ? 'firms keep' : 'players keep'} the lines stored for them. `
      + `${count(stats.linesStale)} have a story that has changed since, so their lines are dropped until captions runs again.`);
  }
  if (unknownPlugins.size) {
    say('Money moved by plugins this script does not know, told as "other" (add them to lib/' + (firms ? 'firm-categories.mjs' : 'categories.mjs') + '):');
    const biggest = [...unknownPlugins.entries()].sort((a, b) => (b[1].inCents + b[1].outCents) - (a[1].inCents + a[1].outCents)).slice(0, 15);
    for (const [key, seen] of biggest) say(`  ${JSON.stringify(key)}: ${money(fromCents(seen.inCents))} in, ${money(fromCents(seen.outCents))} out, ${count(seen.rows)} rows`);
  }
  for (const sample of sampleOf(plan.rendered, options.sample)) {
    say('');
    say(`${sample.name} (${sample.persona}, ${count(sample.txns)} transactions)`);
    say(recapToText(sample.recap));
  }
  say('');
  say(`Against what is stored: ${count(stats.created)} new, ${count(stats.changed)} changed, ${count(stats.unchanged)} unchanged, ${count(stats.removed)} to remove.`);
  if (stats.changedAfterOpening) say(`${count(stats.changedAfterOpening)} of the changed recaps have already been opened by ${firms ? 'someone at the firm' : 'their player'}.`);

  if (!options.apply) {
    say('Dry run: nothing was written. Run again with --apply to store these recaps.');
    return { season, stats, applied: false, failed: stats.failed };
  }
  if (stats.removed > existing.size / 5 && existing.size >= 20 && !options.allowPrune) {
    throw new Error(`This build would remove ${count(stats.removed)} of the ${count(existing.size)} stored recaps. That usually means the season dates are wrong, so nothing was written. Pass --allow-prune if it is intended.`);
  }
  await during('writing recaps', () => target.write(connection, season.edition, plan.rows, { batch: 50, pauseMs: options.pauseMs, progress: progressTo(say) }));
  await during('removing recaps', () => target.remove(connection, season.edition, plan.removed));
  say(`Stored: ${count(plan.rows.length)} written, ${count(stats.removed)} removed. Edition ${season.edition} now holds ${count(existing.size + stats.created - stats.removed)} recaps.`);
  return { season, stats, applied: true, failed: stats.failed };
}

// ── captions ──────────────────────────────────────────────────────────────

/** Runs `worker` over `items` with at most `size` in flight; `halted()` stops new work being taken. */
async function pool(items, size, worker, halted) {
  let next = 0;
  await Promise.all(Array.from({ length: Math.min(size, items.length) }, async () => {
    while (next < items.length && !halted()) {
      const index = next;
      next += 1;
      await worker(items[index], index);
    }
  }));
}

/** An upper bound: list price with no prompt caching, a second request for a quarter of the players. */
function estimateCost(model, effort, todo) {
  if (!PRICES[model]) return null;
  const characters = todo.reduce((sum, player) => sum + JSON.stringify(requestBody(model, effort, player.story.brief, undefined, promptOf(player.story))).length, 0);
  const requests = todo.length * 1.25;
  return costOf(model, { input: (characters / 4) * 1.25, cached: 0, output: requests * 100, reasoning: 0 });
}

const dollars = (cost) => (cost === null ? 'no price on file for this model' : cost < 0.01 ? 'under $0.01' : `about $${cost.toFixed(2)}`);

/**
 * @param deps.askFor  (story, index) => ask function for writeLines; a test passes its own
 * @param deps.env     where the key is read from
 */
export async function runCaptions(connection, options, say = console.log, deps = {}) {
  const env = deps.env ?? process.env;
  const target = targetOf(options);
  const firms = target === TARGETS.firms;
  const noun = firms ? 'firms' : 'players';
  if (!(await during('checking for the table', () => tableExists(connection, target.table)))) throw new Error(target.noTable);
  const flag = await during('reading the flag', () => flagState(connection, target.flag));
  if (options.apply && flag.enabled && !options.allowEnabled) throw new Error(target.flagOn);
  const edition = options.edition ?? await during('finding the newest edition', () => target.latest(connection));
  if (edition === null) throw new Error('No recaps are stored yet: run build --apply first.');

  const pending = [];
  let short = 0;
  await during('reading the stored recaps', async () => {
    for await (const row of target.stored(connection, edition, { onlyWithoutCaptions: true })) {
      const facts = JSON.parse(row.facts);
      const story = target.story(facts, facts.season);
      // A short recap is told with the fixed lines: there is too little in it to write about.
      if (story.p.thin) short += 1;
      else pending.push({ uuid: row.uuid, facts, factsDigest: row.factsDigest, story });
    }
  });
  say(`Edition ${edition}: ${count(pending.length)} ${noun} need closing lines. ${count(short)} short recaps keep the fixed lines.`);
  const todo = options.limit ? pending.slice(0, options.limit) : pending;
  if (!todo.length) return { edition, pending: 0, tally: null };
  if (todo.length < pending.length) say(`Taking the first ${count(todo.length)} (--limit).`);

  const live = options.apply && !deps.askFor;
  if (!options.mock) say(`Model ${options.model}, reasoning effort ${options.effort}. Cost: at most ${dollars(estimateCost(options.model, options.effort, todo))}.`);
  if (!options.apply && !options.mock) {
    say('Dry run: nothing was sent and nothing was written. --mock rehearses with canned lines; --apply sends the briefs and stores the lines.');
    return { edition, pending: pending.length, tally: null };
  }
  if (live && !env.OPENAI_API_KEY) throw new Error('OPENAI_API_KEY is not set.');
  const askFor = deps.askFor ?? (options.mock
    ? mockAsk
    : () => (serialised) => callModel(serialised, { apiKey: env.OPENAI_API_KEY, baseUrl: env.OPENAI_BASE_URL || undefined }));

  const tally = {
    done: 0, written: 0, unsendable: 0, failed: 0, moved: 0, retried: 0,
    sources: { model: 0, retry: 0, template: 0 }, warnings: new Map(), usage: NO_USAGE, lastError: null,
  };
  const samples = [];
  let halt = null;
  const started = Date.now();
  // A run over the whole server takes tens of minutes, so it reports less often than a build does.
  const progress = progressTo(say, 30_000);

  await pool(todo, options.concurrency, async (player, index) => {
    const { story, facts } = player;
    const names = namesIn(facts);
    let stored;
    try {
      const result = await writeLines(story, names, { model: options.model, effort: options.effort, ask: askFor(story, index) });
      tally.usage = addUsage(tally.usage, result.usage);
      if (result.retried) tally.retried += 1;
      if (!result.captions) {
        tally.failed += 1;
        tally.lastError = result.error;
        // A key that is refused, or a model that does not exist, fails every player the same way.
        if (tally.failed >= 5 && tally.done === 0) halt = result.error;
        return;
      }
      stored = result.captions;
      for (const slot of SLOT_NAMES) {
        tally.sources[stored.lines[slot].source] += 1;
        for (const warning of stored.lines[slot].warnings) {
          const kind = warning.split(':')[0];
          tally.warnings.set(kind, (tally.warnings.get(kind) ?? 0) + 1);
        }
      }
    } catch (error) {
      if (!String(error?.message).startsWith('privacy gate:')) throw error;
      // Their name, or the name of someone they traded with, reads as an ordinary word in the brief.
      // Nothing is sent; the marker keeps them out of the queue until their story changes.
      tally.unsendable += 1;
      stored = { v: 1, brief: hashOf(story), skipped: 'privacy-gate', lines: {} };
    }
    const rendered = target.kind.render(facts, stored);
    if (samples.length < options.sample && !stored.skipped) samples.push({ index, persona: story.who.title, scale: story.size, stored, story });
    if (options.apply) {
      const updated = await during('storing closing lines', () => target.writeCaptions(connection, edition, player.uuid, {
        factsDigest: player.factsDigest,
        captions: JSON.stringify(stored),
        recap: stored.skipped ? null : JSON.stringify(rendered.recap),
      }));
      if (updated) tally.written += 1;
      else tally.moved += 1;
    }
    tally.done += 1;
    progress(noun, tally.done + tally.failed, todo.length);
  }, () => halt !== null);

  if (halt !== null) throw new Error(`Stopped: the first ${count(tally.failed)} requests all failed (${halt}). Nothing was stored for them.`);

  for (const sample of samples.sort((a, b) => a.index - b.index)) {
    say('');
    say(`${sample.persona}, a ${sample.scale} season`);
    for (const slot of SLOT_NAMES) {
      const line = sample.stored.lines[slot];
      const text = line.text.replace(/\{([^{}]*)\}/g, (_, name) => sample.story.ph[name].value);
      say(`  ${slot} (${line.source}): ${text}${line.warnings.length ? `   [${line.warnings.join('; ')}]` : ''}`);
    }
  }
  say('');
  const answered = tally.done - tally.unsendable;
  say(`${count(answered)} ${noun} answered in ${elapsed(started)}: ${count(tally.sources.model)} lines accepted first time, `
    + `${count(tally.sources.retry)} after a second request, ${count(tally.sources.template)} replaced by the fixed line.`);
  if (tally.warnings.size) say(`Accepted with a note for a person to read: ${[...tally.warnings.entries()].map(([kind, n]) => `${kind} (${count(n)})`).join(', ')}.`);
  if (tally.unsendable) say(`${count(tally.unsendable)} ${noun} were not sent because a name from their figures reads as an ordinary word in the brief. They keep the fixed lines.`);
  if (tally.failed) say(`${count(tally.failed)} ${noun} got no answer and will be tried again on the next run (last failure: ${tally.lastError}).`);
  if (tally.moved) say(`${count(tally.moved)} ${noun}' figures changed while this ran, so their lines were not stored. Run captions again.`);
  if (!options.mock && !deps.askFor) {
    say(`Tokens: ${count(tally.usage.input)} in (${count(tally.usage.cached)} cached), ${count(tally.usage.output)} out. Cost: ${dollars(costOf(options.model, tally.usage))}.`);
  }
  say(options.apply ? `Stored closing lines for ${count(tally.written)} ${noun}.` : 'Mock run: nothing was sent and nothing was written.');
  return { edition, pending: pending.length, tally };
}

// ── show ──────────────────────────────────────────────────────────────────

export async function runShow(connection, options, say = console.log) {
  const firms = Boolean(options.firms);
  if (!(await during('checking for the table', () => tableExists(connection, firms ? FIRM_TABLE : 'treasury_wrapped')))) throw new Error(firms ? NO_FIRM_TABLE : NO_TABLE);
  const who = firms ? options.firm : options.player;
  const row = await during('reading the recap', () => (firms ? findFirmRecap : findRecap)(connection, who, options.edition));
  if (!row) throw new Error(`No recap is stored for ${firms ? 'firm ' : ''}${JSON.stringify(who)}${options.edition ? ` in edition ${options.edition}` : ''}.`);
  const recap = JSON.parse(row.recap);
  const captions = row.captions === null ? null : JSON.parse(row.captions);
  if (options.json) {
    say(JSON.stringify(firms
      ? { firm_id: row.uuid, edition: row.edition, built_at: row.builtAt, readers_opened: row.readers, facts: JSON.parse(row.facts), captions, recap }
      : { uuid: hexToUuid(row.uuid), edition: row.edition, built_at: row.builtAt, opened_at: row.openedAt, facts: JSON.parse(row.facts), captions, recap }, null, 2));
    return row;
  }
  say(recapToText(recap));
  say('');
  const problem = recapProblem(recap);
  if (problem) say(`${firms ? 'Business' : 'Treasury'} would refuse this recap: ${problem}.`);
  say(`Edition ${row.edition}. Last changed ${row.builtAt} UTC. ${firms ? (row.readers ? `Opened by ${count(row.readers)} ${row.readers === 1 ? 'reader' : 'readers'}.` : 'Not opened yet.') : (row.openedAt ? `Opened ${row.openedAt} UTC.` : 'Not opened yet.')}`);
  if (!captions) say('Closing lines: the fixed ones.');
  else if (captions.skipped) say('Closing lines: the fixed ones; this ' + (firms ? 'firm' : 'player') + '\'s brief is never sent to a model.');
  else say(`Closing lines: ${SLOT_NAMES.map((slot) => `${slot} from ${captions.lines?.[slot]?.source ?? 'template'}`).join(', ')} (${captions.model}).`);
  return row;
}

// ── entry point ───────────────────────────────────────────────────────────

const COMMANDS = { status: runStatus, build: runBuild, captions: runCaptions, show: runShow };

async function main() {
  const options = parseArgs(process.argv.slice(2));
  if (options.command === 'help') {
    console.log(USAGE);
    return;
  }
  const { connection, target } = await during('connecting', () => connect());
  console.log(`Database: ${target}`);
  try {
    const result = await COMMANDS[options.command](connection, options);
    // The rest of the edition was still built; the exit status says it is not all of it.
    if (result?.failed) process.exitCode = 1;
  } finally {
    await connection.end().catch(() => {});
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((error) => {
    console.error(error.usage ? `${error.message}\nRun with --help for the options.` : error.message);
    process.exitCode = 1;
  });
}
