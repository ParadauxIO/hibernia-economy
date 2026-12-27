// The three closing lines of a recap: the fixed templates, the prompt a
// language model is given, the checks every line must pass, and the gate that
// stops anything identifying from being sent.
//
// The model never sees a name, an id or a figure. It writes sentences with
// {placeholders}; this module checks every line and fills in the exact values.
// A rejected line gets one more request that says what was wrong, in fixed
// wording; a line that is still rejected falls back to its template.
import { createHash } from 'node:crypto';
import { FIGURE_KINDS, ownsShop } from './story.mjs';
import { FIRM_EXAMPLES, FIRM_FEEDBACK, FIRM_PROMPT, FIRM_PROMPT_VERSION, firmChecks, firmTemplates } from './firm-captions.mjs';

/** Bump when the prompt, the brief or the checks change in a way that should make stored lines stale. */
export const PROMPT_VERSION = 1;

export const SLOTS = { tagline: 70, highlight: 150, signoff: 110 };
export const SLOT_NAMES = Object.keys(SLOTS);

// ── prompt ────────────────────────────────────────────────────────────────

// One list feeds both the prompt and the check that a line was not copied from it.
export const EXAMPLES = [
  ['tagline', 'Your idea of a quiet shift is ambitious.'],
  ['tagline', 'Clock in. Move money. Repeat.'],
  ['tagline', 'Fresh off the boat, wallet intact.'],
  ['highlight', 'Your shops rang up {shop_sales}, and nothing sold better than {best_seller}.'],
  ['highlight', '{paydays} paydays and {wages} in wages. Somebody read the employee handbook.'],
  ['highlight', '{bounty_income} in bounties says the wanted posters were never just decoration.'],
  ['highlight', 'Other people\'s shops paid you {item_sales} for your trouble, with {top_item_supplied} leading the way.'],
  ['highlight', 'You turned up on {joined_on} and the ledger has been politely waiting ever since.'],
  ['signoff', 'The treasury sends its regards, and {fines_count} receipts.'],
  ['signoff', 'The ledger suggests you may want a day off.'],
  ['signoff', 'The job board is hiring whenever you fancy it.'],
  ['signoff', 'Good to have you back. The market kept your seat warm.'],
];

export const DEVELOPER_PROMPT = `You write short caption lines for a "season wrapped" recap that one player sees inside a Minecraft roleplay server with a player-run economy. Players earn wages, run chest shops and firms, take job payouts, collect bounties, pay taxes and are sometimes fined by the in-game government. All money is in-game currency. The player reads the recap in the game, so they are online and playing at the moment they see it.

You receive one JSON brief about one player. Write three lines for that player:
- tagline: a short line shown under their persona title. Keep it under about sixty characters. Placeholders are optional here.
- highlight: one sentence about the most striking thing in their season. Use one or two placeholders.
- signoff: a short closing line for the final screen. One placeholder at most, or none.

Voice: speak to the player as "you". Warm, playful, a little cheeky, like a friendly announcer who has clearly read the ledger. Dry understatement works well. British English spelling. Plain text only.

What the brief tells you:
- persona: the title the player has been given. Write to fit it, but do not repeat the title itself.
- scale: how big their season was next to other players: tiny, small, moderate, big or huge. Match your enthusiasm to it. For a tiny or small season be welcoming and light: do not pretend they were a tycoon, and never tease them for doing little. Keep grand words such as empire, mogul or tireless for big and huge seasons.
- angle: the tone to lean towards. Do not name it.
- about_them: true statements about the player. Rely on these and on nothing else; do not invent habits, shops, jobs or events that are not stated. A quiet account does not mean the player was absent, because many people play without touching money; only say they were away when about_them says so.
- details: extra facts, including shop_role, shop_size and the names of items, so that your sentences fit and you can play on words.
- placeholders: the figures you may use, each with a description of exactly what it measures.

Hard rules:
1. Never write a digit, an amount, a rank, a date or a count yourself, not even spelled out as a word. Every figure comes from a placeholder such as {money_in}; the game fills in the exact value later.
2. Use only the placeholders listed in the brief, written exactly as {name} with both braces. Never invent one. Two per line at most.
3. A placeholder is replaced by a bare value: an amount of money with its currency symbol, a count, a date, an item name or a name. Write the sentence so it reads naturally around that value. Item names arrive in lower case and already plural where needed, so never add a letter or an article to them. Do not add a currency symbol, a percent sign or a hash sign yourself.
4. Each figure stands on its own. Never say or suggest that one figure happened during, because of, before or after another: an amount was not earned during a streak, on the busiest day or within a number of days unless the placeholder's description says so. Use each figure for exactly what its description says and for nothing else; the total of all money is not what firms paid, and it is not wages. For a top item, details says how much of the total it made up: say mostly or chiefly only when it made up most; otherwise say it led the list or was the biggest single item.
5. You cannot see the figures, so never compare two of them with each other: do not say one was more, less, larger, smaller, ahead of or close behind another. When a comparison is true, about_them states it in words; use only those.
6. Believe the descriptions. If a streak's description says it ended, speak of it in the past; never say it is still going and never tell them to keep it alive. Only mention the player's own shop, shelves, tills, stock or customers when shop_role says they run a shop, and match shop_size when it is given.
7. Say "season", never "year".
8. No names of people, firms, servers or real-world brands; a name may only appear through a placeholder. No emoji, hashtags, markup, quotation marks around a line or line breaks. Do not use a dash as punctuation; use a comma, a full stop or a semicolon.
9. Be kind. Tease lightly at most. Fines are part of the roleplay and fair game for one gentle joke, in one line only; never suggest real wrongdoing and never moralise. If about_them says the player was away, welcome them back; never say goodbye and never suggest they have left.
10. The examples below show the voice only. Never reuse their wording or their sentence shapes, and do not open all three lines the same way.

Examples of the voice, each written for a different player:
${EXAMPLES.map(([slot, text]) => `- ${slot}: ${text}`).join('\n')}`;

export const SCHEMA = {
  type: 'object',
  properties: {
    tagline: { type: 'string', description: 'Short line under the persona title.' },
    highlight: { type: 'string', description: 'One sentence about their standout stat, with one or two placeholders.' },
    signoff: { type: 'string', description: 'Short closing line.' },
  },
  required: ['tagline', 'highlight', 'signoff'],
  additionalProperties: false,
};

/** Changes whenever what would be sent for this player changes, so stored lines can be told from stale ones. */
export function briefHash(brief, firm = false) {
  if (firm) return createHash('sha256').update(`firm${FIRM_PROMPT_VERSION}\n${FIRM_PROMPT}\n${JSON.stringify(brief)}`).digest('hex').slice(0, 16);
  return createHash('sha256').update(`${PROMPT_VERSION}\n${DEVELOPER_PROMPT}\n${JSON.stringify(brief)}`).digest('hex').slice(0, 16);
}

/** The hash a story's lines were written for: a firm's story has its own prompt. */
export const hashOf = (story) => briefHash(story.brief, Boolean(story.firm));
export const promptOf = (story) => (story.firm ? FIRM_PROMPT : DEVELOPER_PROMPT);

// ── templates: the lines for thin histories, and the fallback for a rejected line ──

export function templates(who, ph, firm = false) {
  if (firm) return firmTemplates(who, ph);
  const has = (...names) => names.every((n) => n in ph);
  const plain = has('days_active') ? 'Money moved on your account on {days_active} days this season.'
    : has('money_in') ? '{money_in} has come into your account so far.' : 'Your ledger is open and waiting.';
  const moved = has('money_in') ? '{money_in} moved into your account this season.' : plain;
  const byPersona = {
    shopOwner: {
      tagline: 'Open for business.',
      highlight: has('shop_sales', 'best_seller') ? 'Your shops took in {shop_sales}. Best seller: {best_seller}.' : has('shop_sales') ? 'Your shops took in {shop_sales} this season.' : plain,
      signoff: 'Thanks for keeping the shelves stocked.',
    },
    supplier: {
      tagline: 'Every shop needs a supplier.',
      highlight: has('item_sales', 'top_item_supplied') ? 'Selling to other shops earned you {item_sales}. Top earner: {top_item_supplied}.' : has('item_sales') ? 'Selling to other shops earned you {item_sales} this season.' : plain,
      signoff: 'The shops will be glad to see you again.',
    },
    spender: {
      tagline: 'A friend to every shopkeeper.',
      highlight: has('shop_spend', 'top_item_bought') ? 'You spent {shop_spend} in shops. Biggest buy: {top_item_bought}.' : has('shop_spend') ? 'You spent {shop_spend} in shops this season.' : plain,
      signoff: 'The shopkeepers send their thanks.',
    },
    jobs: {
      tagline: 'Hard work, one payout at a time.',
      highlight: has('job_income', 'job_payouts') ? 'Your jobs paid out {job_income} across {job_payouts} payouts.' : has('job_income') ? 'Your jobs paid out {job_income} this season.' : plain,
      signoff: 'Take a break. You have earned it.',
    },
    finance: { tagline: 'Money never sat still on your watch.', highlight: moved, signoff: 'Same again next season?' },
    crime: {
      tagline: 'Wanted posters were your to-do list.',
      highlight: has('bounty_income') ? 'You collected {bounty_income} in bounties.' : plain,
      signoff: 'Stay sharp out there.',
    },
    wages: {
      tagline: 'Clocked in and paid on time.',
      highlight: has('paydays', 'wages') ? '{paydays} paydays brought you {wages} in wages.' : plain,
      signoff: 'See you at work.',
    },
    property: { tagline: 'Location, location, location.', highlight: moved, signoff: 'See you on the property ladder.' },
    newcomer: {
      tagline: 'New in town.',
      highlight: has('joined_on') ? 'You arrived on {joined_on}. Welcome.' : plain,
      signoff: 'Your first full season starts here.',
    },
    minimalist: { tagline: 'Travelling light.', highlight: plain, signoff: 'The ledger is here whenever you need it.' },
    tourist: {
      tagline: 'Just passing through.',
      highlight: has('joined_on') ? 'You first dropped in on {joined_on}.' : plain,
      signoff: 'Stay a while this time.',
    },
  };
  return byPersona[who.key];
}

// ── validation and rendering ──────────────────────────────────────────────

const TOKEN = /\{([^{}]*)\}/g;
const NUMBER_WORDS = /\b(two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundreds?|thousands?|millions?|billions?|dozens?|twice|thrice|double|triple|half|first|third|fourth|fifth)\b/i;
const RUDE = /\b(damn|hell|crap|arse|ass|bloody|bastard|shit|fuck\w*|piss\w*|idiot|stupid|loser)\b/i;
// Fines are fair game for a joke; words that suggest real wrongdoing are not.
const SENSITIVE = /\b(criminals?|crooks?|thie(f|ves)|fraud\w*|scam\w*|jail\w*|prison\w*|arrest\w*|guilty|illegal\w*|launder\w*|brib\w*|corrupt\w*|evad\w*|evasion)\b/i;
// Letters, spaces and ordinary sentence punctuation. Anything else is rejected.
const ALLOWED = /^[A-Za-z .,;:!?'"()\-‘’“”–—…À-ÿ/]*$/;
// Wording that only fits a player who runs a shop, a streak that is still running, or a player who is leaving.
const OWN_SHOP = /\byour (own )?(shops?(?! spend)|tills?|shelves|counters?|stalls?|stock|customers)\b|\brestock\w*/i;
const STREAK_RUNNING = /\b(still|and counting|alive|ticking|rolling|keep (it|that|the|your) (streak|run)|going strong|keeps going)\b/i;
const FAREWELL = /\b(farewell|goodbye|so long|fad(e|es|ed|ing)|you left|rest well|until next season)\b/i;
// The model cannot see the figures, so a line that sets two of them against each other is a guess.
// Kept to wording that ranks one figure against another: "ahead of the pack" and "a little more" are fine.
const COMPARISON = /\b((more|less|fewer) than|larger|smaller|bigger|greater|lesser|higher|lower|(close|just|not far|right) behind|just ahead|outpac\w*|outweigh\w*|outstrip\w*|outdid|exceed\w*|eclips\w*|dwarf\w*|(nearly|almost|twice|half) as)\b/i;

export function render(text, ph) {
  return text.replace(TOKEN, (_, name) => ph[name].value);
}

const escapeRegExp = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const asWord = (name) => new RegExp(`(?<![A-Za-z0-9_])${escapeRegExp(name)}(?![A-Za-z0-9_])`, 'i');

/** A line as bare words, with every placeholder reduced to one marker, for comparing lines with each other. */
function wordsOf(text) {
  return text.replace(TOKEN, ' ~ ').replace(/[‘’]/g, '\'').toLowerCase().replace(/[^a-z~' ]+/g, ' ').split(/\s+/).filter(Boolean);
}

/** The longest run of consecutive words two lines have in common. */
function sharedRun(a, b) {
  let best = 0;
  const row = new Array(b.length + 1).fill(0);
  for (let i = 1; i <= a.length; i += 1) {
    let diagonal = 0;
    for (let j = 1; j <= b.length; j += 1) {
      const above = row[j];
      row[j] = a[i - 1] === b[j - 1] ? diagonal + 1 : 0;
      if (row[j] > best) best = row[j];
      diagonal = above;
    }
  }
  return best;
}

const EXAMPLE_WORDS = EXAMPLES.map(([, text]) => wordsOf(text));
const FIRM_EXAMPLE_WORDS = [...EXAMPLE_WORDS, ...FIRM_EXAMPLES.map(([, text]) => wordsOf(text))];
const COPY_RUN = 5;

/**
 * Checks one line against one player. Errors reject the line; warnings are kept
 * with it for a person to read.
 *
 * @param context.player  the derived figures, to compare wording with the facts
 * @param context.title   the persona title, which a line must not repeat
 * @param context.names   names that must never appear outside a placeholder
 * @param context.checkCopies  false for the fixed templates
 */
export function validateLine(slot, text, ph, context = {}) {
  const errors = [];
  const warnings = [];
  if (typeof text !== 'string' || !text.trim()) return { errors: ['empty'], warnings, rendered: null };
  if (text !== text.trim()) errors.push('leading or trailing whitespace');
  if (/[\r\n\t]/.test(text)) errors.push('line break or tab');

  const used = [...text.matchAll(TOKEN)].map((m) => m[1]);
  const unknown = used.filter((name) => !Object.hasOwn(ph, name));
  if (unknown.length) errors.push(`unknown placeholder: ${unknown.map((n) => `{${n}}`).join(', ')}`);

  const prose = text.replace(TOKEN, ' ');
  if (/[{}]/.test(prose)) errors.push('stray brace');
  if (/\d/.test(prose)) errors.push('digit written by the model');
  if (!ALLOWED.test(prose)) {
    // Digits already have their own error above.
    const bad = [...new Set([...prose].filter((ch) => !ALLOWED.test(ch) && !/\d/.test(ch)))].join(' ');
    if (bad) errors.push(`character not allowed: ${bad}`);
  }
  if (/^['"‘“]/.test(text) && /['"’”]$/.test(text)) errors.push('wrapped in quotation marks');
  if (RUDE.test(prose)) errors.push(`unkind or rude word: ${prose.match(RUDE)[0]}`);
  if (SENSITIVE.test(prose)) errors.push(`could imply wrongdoing: ${prose.match(SENSITIVE)[0]}`);
  if ((context.names ?? []).some((name) => asWord(name).test(prose))) errors.push('contains a real name');
  const examples = context.firm ? FIRM_EXAMPLE_WORDS : EXAMPLE_WORDS;
  if (context.checkCopies !== false && examples.some((example) => sharedRun(wordsOf(text), example) >= COPY_RUN)) errors.push('copies an example line');
  if (used.length > 2) errors.push('more than two placeholders in one line');
  const figures = new Set(used.filter((name) => FIGURE_KINDS.has(ph[name]?.kind)));
  if (figures.size >= 2 && COMPARISON.test(prose)) errors.push(`compares two figures: ${prose.match(COMPARISON)[0]}`);
  const title = context.title?.replace(/^The /, '');
  if (title && asWord(title).test(prose)) errors.push('repeats the persona title');
  if (/\byears?\b/i.test(prose)) errors.push('says year');

  if (context.firm) firmChecks(context.firm, text, prose, errors, warnings);
  const p = context.player;
  if (p) {
    if (!ownsShop(p) && OWN_SHOP.test(prose)) errors.push('talks about their own shop, but they do not run one');
    if (p.away && FAREWELL.test(prose)) errors.push('says goodbye to a player who has just come back');
    if (!p.streakLive && /streak|\{streak_days\}|\brun\b/i.test(text) && STREAK_RUNNING.test(prose)) warnings.push('their streak is over, but the line may say it is running');
  }
  if (NUMBER_WORDS.test(prose)) warnings.push(`number word: ${prose.match(NUMBER_WORDS)[0]}`);
  if (slot === 'highlight' && used.length === 0) warnings.push('highlight has no placeholder');
  if (/[–—]|\s-\s/.test(prose)) warnings.push('dash used as punctuation');

  let rendered = null;
  if (!unknown.length) {
    rendered = render(text, ph);
    if (rendered.length > SLOTS[slot]) errors.push(`too long once filled in: ${rendered.length} > ${SLOTS[slot]}`);
  }
  return { errors, warnings, rendered };
}

// What the model is told about a rejected line. Fixed wording, so nothing the model wrote is ever sent back.
const FEEDBACK = [
  [/^empty/, 'was empty'],
  [/whitespace/, 'had stray spaces at the start or end'],
  [/line break/, 'contained a line break'],
  [/unknown placeholder|stray brace/, 'used a placeholder that is not in this player\'s list, or left a brace open'],
  [/digit/, 'contained a digit (figures may only come from placeholders)'],
  [/character not allowed/, 'contained a symbol that is not allowed'],
  [/quotation/, 'was wrapped in quotation marks'],
  [/unkind/, 'contained an unkind word'],
  [/wrongdoing/, 'used a word that suggests real wrongdoing'],
  [/real name/, 'contained a name (names may only come from placeholders)'],
  [/too long/, 'was too long once the figures were filled in (make it shorter)'],
  [/copies an example/, 'reused the wording of an example line'],
  [/more than two placeholders/, 'used more than two placeholders (two is the limit for one line)'],
  [/compares two figures/, 'compared two figures with each other (each figure must stand on its own)'],
  [/persona title/, 'repeated the persona title'],
  [/says year/, 'said year instead of season'],
  [/their own shop/, 'spoke of the player\'s own shop, but shop_role says they do not run one'],
  [/goodbye/, 'said goodbye, but the player has only just come back'],
  ...FIRM_FEEDBACK,
];

export function feedbackFor(lines) {
  const parts = [];
  for (const [slot, line] of Object.entries(lines)) {
    if (line.ok) continue;
    const reasons = [...new Set(line.errors.map((e) => FEEDBACK.find(([pattern]) => pattern.test(e))?.[1] ?? 'was not usable'))];
    parts.push(`the ${slot} ${reasons.join(' and ')}`);
  }
  return `Your previous attempt for this player had problems: ${parts.join('; ')}. Write all three lines again, avoiding these problems.`;
}

const UNREADABLE = 'Your previous attempt for this player could not be read. Write all three lines again.';

/** What validateLine is told about whoever the lines are for. */
const contextOf = (story, names) => (story.firm
  ? { firm: story, title: story.who.title, names }
  : { player: story.p, title: story.who.title, names });

function judge(captions, slots, story, names) {
  const lines = {};
  for (const slot of slots) {
    const raw = captions?.[slot];
    const check = validateLine(slot, raw, story.ph, contextOf(story, names));
    lines[slot] = { raw, ok: check.errors.length === 0, errors: check.errors, warnings: check.warnings };
  }
  return lines;
}

const mentionsFines = (raw) => typeof raw === 'string' && /\bfine[sd]?\b|\{fines_/i.test(raw);

/** A template that cannot be rendered is a bug in this script, so it fails loudly. */
export function checkedTemplates(story) {
  const lines = templates(story.who, story.ph, Boolean(story.firm));
  for (const slot of SLOT_NAMES) {
    const check = validateLine(slot, lines[slot], story.ph, { checkCopies: false, ...(story.firm ? { firm: story } : {}) });
    if (check.errors.length) throw new Error(`template ${story.who.key}.${slot} is invalid: ${check.errors.join('; ')}`);
  }
  return lines;
}

// ── privacy gate ──────────────────────────────────────────────────────────

const NEVER_SEND = ['democracycraft', 'statecraft', 'hibernia', 'paradaux', 'tasklie', 'taskl.ie'];
const UUID_SHAPE = /[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}/i;

/** Every name in one player's figures: their own, and whoever they paid or were paid by. */
export function namesIn(facts) {
  return [facts.name, facts.payee?.name, facts.payer?.name]
    .filter((name) => typeof name === 'string' && name.length >= 3 && /[A-Za-z]/.test(name));
}

/**
 * Fails closed: a request that carries a figure, an id, the player's name or
 * the name of anyone they traded with is never sent. Returns the exact bytes
 * that may be sent.
 */
export function assertSafeToSend(body, names) {
  const about = body.input.filter((message) => message.role === 'user').map((message) => message.content);
  for (const content of about) {
    if (/\d/.test(content)) throw new Error('privacy gate: a message about the player contains a digit');
    if (names.some((name) => asWord(name).test(content))) throw new Error('privacy gate: a message about the player contains a name from their figures');
  }
  const serialised = JSON.stringify(body);
  if (UUID_SHAPE.test(serialised)) throw new Error('privacy gate: the request contains an id');
  if (NEVER_SEND.some((word) => serialised.toLowerCase().includes(word))) throw new Error('privacy gate: the request names the server or the project');
  return serialised;
}

// ── the model call ────────────────────────────────────────────────────────

// USD per million tokens, from the OpenAI pricing page on 2026-12-24.
export const PRICES = { 'gpt-6-luna': { input: 0.1, cached: 0.01, output: 0.5 } };
export const DEFAULT_MODEL = 'gpt-6-luna';
export const NO_USAGE = { input: 0, cached: 0, output: 0, reasoning: 0 };
export const addUsage = (a, b) => ({ input: a.input + b.input, cached: a.cached + b.cached, output: a.output + b.output, reasoning: a.reasoning + b.reasoning });

export function costOf(model, usage) {
  const price = PRICES[model];
  if (!price) return null;
  return ((usage.input - usage.cached) * price.input + usage.cached * price.cached + usage.output * price.output) / 1e6;
}

export function requestBody(model, effort, brief, feedback, prompt = DEVELOPER_PROMPT) {
  const input = [
    { role: 'developer', content: prompt },
    { role: 'user', content: JSON.stringify(brief) },
  ];
  if (feedback) input.push({ role: 'user', content: feedback });
  return {
    model,
    input,
    reasoning: { effort },
    text: { format: { type: 'json_schema', name: 'wrapped_captions', strict: true, schema: SCHEMA } },
    // The cap covers reasoning tokens too, so it is generous; three lines need about a hundred.
    max_output_tokens: 4000,
    // Nothing is kept on the provider's side.
    store: false,
  };
}

/** Never lets a credential, or a provider message that might echo one, reach the console. */
function describeFailure(status, payload) {
  if (status === 401 || status === 403) return `HTTP ${status} (the key was refused)`;
  const error = payload?.error ?? {};
  const message = String(error.message ?? '').replace(/sk-[A-Za-z0-9_*.\-]+/g, 'sk-[redacted]').slice(0, 300);
  return `HTTP ${status} ${error.type ?? ''} ${error.code ?? ''} ${message}`.replace(/\s+/g, ' ').trim();
}

/**
 * One request to the OpenAI Responses API. `serialised` must come from
 * assertSafeToSend. Retries rate limits and server errors with a back-off.
 */
export async function callModel(serialised, { apiKey, baseUrl = 'https://api.openai.com/v1', fetchImpl = fetch, pause = (ms) => new Promise((r) => setTimeout(r, ms)) }) {
  const started = Date.now();
  let lastFailure = 'no attempt made';
  for (let attempt = 0; attempt < 4; attempt += 1) {
    if (attempt > 0) await pause(Math.min(30_000, 2000 * 2 ** attempt));
    let res;
    try {
      res = await fetchImpl(`${baseUrl.replace(/\/+$/, '')}/responses`, {
        method: 'POST',
        headers: { 'content-type': 'application/json', authorization: `Bearer ${apiKey}` },
        body: serialised,
        signal: AbortSignal.timeout(120_000),
      });
    } catch (e) {
      lastFailure = `network: ${e.name}`;
      continue;
    }
    const payload = await res.json().catch(() => null);
    if (res.status === 429 || res.status >= 500) { lastFailure = describeFailure(res.status, payload); continue; }
    if (!res.ok) return { error: describeFailure(res.status, payload), ms: Date.now() - started, usage: NO_USAGE };

    const usage = payload?.usage ?? {};
    const result = {
      ms: Date.now() - started,
      usage: {
        input: usage.input_tokens ?? 0,
        cached: usage.input_tokens_details?.cached_tokens ?? 0,
        output: usage.output_tokens ?? 0,
        reasoning: usage.output_tokens_details?.reasoning_tokens ?? 0,
      },
    };
    if (payload?.status !== 'completed') return { ...result, error: `response ${payload?.status}: ${payload?.incomplete_details?.reason ?? 'no reason given'}` };
    const parts = (payload.output ?? []).filter((o) => o.type === 'message').flatMap((o) => o.content ?? []);
    if (parts.some((c) => c.type === 'refusal')) return { ...result, error: 'the model refused' };
    try {
      return { ...result, captions: JSON.parse(parts.find((c) => c.type === 'output_text')?.text) };
    } catch {
      return { ...result, error: 'output was not valid JSON' };
    }
  }
  return { error: `gave up after retries: ${lastFailure}`, ms: Date.now() - started, usage: NO_USAGE };
}

// ── one player's lines ────────────────────────────────────────────────────

/**
 * Asks for one player's three lines, checks them, asks once more for any that
 * were rejected, and falls back to the template for a line rejected twice.
 *
 * @param ask  (serialisedRequest) => { captions } | { error }, plus usage
 * @returns `captions` to store, or null when no request got an answer (so a
 *          later run tries again), and the usage either way.
 */
export async function writeLines(story, names, { model, effort, ask }) {
  const fallback = checkedTemplates(story);
  const request = (feedback) => assertSafeToSend(requestBody(model, effort, story.brief, feedback, promptOf(story)), names);
  // Both requests are checked before the first is sent, so a player is either sendable or not.
  const first = request();
  request(feedbackFor({ tagline: { ok: false, errors: ['empty'] } }));

  let usage = NO_USAGE;
  const attempts = [];
  const one = await ask(first);
  usage = addUsage(usage, one.usage ?? NO_USAGE);
  attempts.push(one.error ? null : judge(one.captions, SLOT_NAMES, story, names));
  const failing = SLOT_NAMES.filter((slot) => !attempts[0]?.[slot]?.ok);
  let retried = false;
  if (failing.length) {
    retried = true;
    const two = await ask(request(attempts[0] ? feedbackFor(attempts[0]) : UNREADABLE));
    usage = addUsage(usage, two.usage ?? NO_USAGE);
    attempts.push(two.error ? null : judge(two.captions, failing, story, names));
    if (one.error && two.error) return { captions: null, usage, retried, error: two.error };
  }

  const lines = {};
  for (const slot of SLOT_NAMES) {
    const [a, b] = attempts.map((attempt) => attempt?.[slot]);
    if (a?.ok) lines[slot] = { text: a.raw, source: 'model', warnings: a.warnings };
    else if (b?.ok) lines[slot] = { text: b.raw, source: 'retry', warnings: b.warnings };
    else lines[slot] = { text: fallback[slot], source: 'template', warnings: [] };
  }
  const fined = SLOT_NAMES.filter((slot) => lines[slot].source !== 'template' && mentionsFines(lines[slot].text));
  if (fined.length > 1) lines[fined.at(-1)].warnings.push('fines mentioned in more than one line');
  return { captions: { v: 1, model, effort, prompt: PROMPT_VERSION, brief: hashOf(story), lines }, usage, retried };
}

/**
 * The lines to show for one player: stored model lines when they still belong
 * to this brief and still pass every check against today's figures, and the
 * template otherwise.
 */
export function linesToShow(story, stored, names) {
  const fallback = checkedTemplates(story);
  const fresh = stored && stored.v === 1 && stored.brief === hashOf(story);
  const shown = {};
  let fromModel = 0;
  for (const slot of SLOT_NAMES) {
    const line = fresh ? stored.lines?.[slot] : null;
    const usable = line && line.source !== 'template'
      && validateLine(slot, line.text, story.ph, contextOf(story, names)).errors.length === 0;
    if (usable) fromModel += 1;
    shown[slot] = render(usable ? line.text : fallback[slot], story.ph);
  }
  return { shown, fresh: Boolean(fresh), fromModel };
}

/** Canned output, some of it deliberately wrong, to exercise the checks and the retry without a key. */
export function mockAsk(story, index) {
  const adjectives = ['steady', 'lively', 'curious', 'patient', 'bold', 'quiet', 'busy', 'bright', 'careful', 'cheerful'];
  const places = ['ledger', 'market', 'treasury', 'counting house', 'bank'];
  const adjective = adjectives[index % 10];
  const place = places[Math.floor(index / 10) % 5];
  const main = (story.firm ? ['shop_sales', 'shop_customers', 'staff_paid', 'transactions'] : ['shop_sales', 'item_sales', 'wages', 'money_in']).find((n) => n in story.ph);
  let calls = 0;
  return async () => {
    calls += 1;
    const captions = {
      tagline: `A ${adjective} season for the ${place}.`,
      highlight: main ? `{${main}} came your way, which the ${place} found rather ${adjective}.` : `The ${place} found your season rather ${adjective}.`,
      signoff: `The ${place} looks forward to another ${adjective} season.`,
    };
    if (calls === 1) {
      if (index % 6 === 0) captions.tagline = 'Top 3 on everybody’s list.';
      if (index % 6 === 1) captions.highlight = 'Your net worth hit {net_worth} and the bank sent flowers.';
      if (index % 6 === 3) captions.tagline = EXAMPLES[1][1];
    } else if (index % 12 === 0) {
      captions.tagline = 'Still top 3, somehow.';
    }
    return { captions, usage: NO_USAGE };
  };
}
