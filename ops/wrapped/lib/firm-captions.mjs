// The closing lines of a firm's recap: the prompt a language model is given, the
// fixed lines, and the checks that go beyond the player ones. captions.mjs uses
// this module and fills in the rest (placeholders, privacy gate, retries), so
// everything here stays free of imports from it.
//
// The voice is "your firm": the reader is somebody who works there, and the
// money is the firm's, never theirs.

/** Bump when the firm prompt, brief or checks change in a way that should make stored lines stale. */
export const FIRM_PROMPT_VERSION = 1;

export const FIRM_EXAMPLES = [
  ['tagline', 'Your firm kept the tills warm.'],
  ['tagline', 'Open early, closed late, and always busy.'],
  ['highlight', 'Your firm\'s shops took in {shop_sales}, and nothing sold better than {best_seller}.'],
  ['highlight', '{shop_customers} different customers came back through the door this season.'],
  ['highlight', 'Your firm put {staff_paid} into its employees\' accounts. Nobody here works for exposure.'],
  ['highlight', 'Your firm swapped money with {trading_partners} different players and firms.'],
  ['signoff', 'The doors open again whenever your firm is ready.'],
  ['signoff', 'Here is to the next opening day.'],
];

export const FIRM_PROMPT = `You write short caption lines for a "business wrapped" recap of one firm inside a Minecraft roleplay server with a player-run economy. Firms are player-run businesses: they run chest shops, employ other players and trade with players and other firms. All money is in-game currency. The recap is read in the game by somebody who works at the firm, so they are online and playing at the moment they see it.

You receive one JSON brief about one firm. Write three lines for that firm:
- tagline: a short line shown under the firm's persona title. Keep it under about sixty characters. Placeholders are optional here.
- highlight: one sentence about the most striking thing in the firm's season. Use one or two placeholders.
- signoff: a short closing line for the final screen. One placeholder at most, or none.

Voice: speak about "your firm" and to its people as "you" or "your team". Never use "we" or "our". The money belongs to the firm and never to the reader: write "your firm took in", never "you earned" or "you made". Warm, playful, a little cheeky, like a friendly announcer who has read the firm's ledger. Dry understatement works well. British English spelling. Plain text only.

What the brief tells you:
- persona: the title the firm has been given. Write to fit it, but do not repeat the title itself.
- scale: how big the firm's season was next to other firms: tiny, small, moderate, big or huge. Match your enthusiasm to it. For a tiny or small season be welcoming and light: do not pretend it was a corporate giant, and never tease it for doing little. Keep grand words such as empire, tycoon or tireless for big and huge seasons.
- angle: the tone to lean towards. Do not name it.
- about_the_firm: true statements about the firm. Rely on these and on nothing else; do not invent products, staff, events or habits that are not stated. A quiet ledger does not mean the firm was closed.
- details: extra facts, including shop_role, shop_size and the names of items, so that your sentences fit and you can play on words.
- placeholders: the figures you may use, each with a description of exactly what it measures.

Hard rules:
1. Never write a digit, an amount, a rank, a date or a count yourself, not even spelled out as a word. Every figure comes from a placeholder such as {shop_sales}; the game fills in the exact value later.
2. Use only the placeholders listed in the brief, written exactly as {name} with both braces. Never invent one. Two per line at most.
3. A placeholder is replaced by a bare value: an amount of money with its currency symbol, a count, a date, an item name or a name. Write the sentence so it reads naturally around that value. Item names arrive in lower case and already plural where needed, so never add a letter or an article to them. Do not add a currency symbol, a percent sign or a hash sign yourself.
4. Each figure stands on its own. Never say or suggest that one figure happened during, because of, before or after another. Use each figure for exactly what its description says and for nothing else. Money that came into a firm's accounts is mostly deposits and payments from players, so never call it sales, revenue, earnings, income or takings unless the description says so. Never speak of profit or loss: the brief has no costs. For a top item, details says how much of the total it made up: say mostly or chiefly only when it made up most.
5. You cannot see the figures, so never compare two of them with each other: do not say one was more, less, larger, smaller, ahead of or close behind another. When a comparison is true, about_the_firm states it in words; use only those.
6. Believe the descriptions. If a streak's description says it ended, speak of it in the past; never say it is still going. Only mention the firm's shops, shelves, tills, stock or storefront when shop_role says the firm runs shops, and match shop_size when it is given.
7. Say "season", never "year".
8. No names of people, firms, servers or real-world brands; a name may only appear through a placeholder. No emoji, hashtags, markup, quotation marks around a line or line breaks. Do not use a dash as punctuation; use a comma, a full stop or a semicolon.
9. Be kind. Tease lightly at most; never suggest real wrongdoing and never moralise.
10. The examples below show the voice only. Never reuse their wording or their sentence shapes, and do not open all three lines the same way.

Examples of the voice, each written for a different firm:
${FIRM_EXAMPLES.map(([slot, text]) => `- ${slot}: ${text}`).join('\n')}`;

/** The fixed lines for a firm: used for every short recap, and when a line from the model is rejected twice. */
export function firmTemplates(who, ph) {
  const has = (...names) => names.every((n) => n in ph);
  const plain = has('days_active') ? 'Money moved on your firm\'s accounts on {days_active} days this season.' : 'Your firm\'s ledger is open and waiting.';
  const byPersona = {
    marketLeader: {
      tagline: 'The shelves were never empty.',
      highlight: has('shop_sales', 'best_seller') ? 'Your firm\'s shops took in {shop_sales}. Best seller: {best_seller}.' : has('shop_sales') ? 'Your firm\'s shops took in {shop_sales} this season.' : plain,
      signoff: 'Thanks for keeping the shop open.',
    },
    merchant: {
      tagline: 'Open for business.',
      highlight: has('shop_sales', 'best_seller') ? 'Your firm\'s shops took in {shop_sales}. Best seller: {best_seller}.' : has('shop_sales') ? 'Your firm\'s shops took in {shop_sales} this season.' : plain,
      signoff: 'The customers will be back.',
    },
    payroll: {
      tagline: 'Everyone gets paid on time.',
      highlight: has('staff_paid') ? 'Your firm paid {staff_paid} into its employees\' accounts.' : plain,
      signoff: 'A good team is worth it.',
    },
    clearing: {
      tagline: 'Money passes through here.',
      highlight: has('transactions') ? '{transactions} transactions passed through your firm\'s accounts this season.' : plain,
      signoff: 'The ledger never sleeps.',
    },
    connected: {
      tagline: 'Everybody knows your firm.',
      highlight: has('trading_partners') ? 'Your firm exchanged money with {trading_partners} different players and firms.' : plain,
      signoff: 'See you at the next deal.',
    },
    steady: { tagline: 'Steady as she goes.', highlight: plain, signoff: 'The ledger is here whenever you need it.' },
    newVenture: {
      tagline: 'New on the high street.',
      highlight: has('founded_on') ? 'Your firm was set up on {founded_on}. Welcome.' : plain,
      signoff: 'Your first full season starts here.',
    },
    quiet: { tagline: 'Travelling light.', highlight: plain, signoff: 'The ledger is here whenever you need it.' },
  };
  return byPersona[who.key];
}

const NO_SHOP = /\b(shops?|tills?|shelves|stock\w*|storefronts?|restock\w*|counters?|stalls?)\b/i;
const PROFIT = /\b(profit\w*|loss(es)?|lost money|in the red|in the black|net worth)\b/i;
const CREDITS_READER = /\byou (made|earned|took|sold|paid|spent|banked|pocketed)\b|\byour (earnings|income|revenue|takings)\b/i;
const FIRST_PERSON = /\b(we|our|ours|us)\b/i;
const MONEY_WORDS = /\b(revenue|sales|sold|earn\w*|takings|income|turnover|profit\w*|made)\b/i;

/**
 * The checks only a firm's line needs.
 *
 * @param story  the firm's story: story.p are its derived figures
 */
export function firmChecks(story, text, prose, errors, warnings) {
  const p = story.p;
  if (!p.ownsShop && NO_SHOP.test(prose)) errors.push('mentions a shop, but the firm runs none');
  if (PROFIT.test(prose)) errors.push(`speaks of profit or loss: ${prose.match(PROFIT)[0]}`);
  if (CREDITS_READER.test(prose)) errors.push('credits the reader with the firm\'s money');
  if (FIRST_PERSON.test(prose)) errors.push('speaks as the firm');
  // The total that came in is mostly deposits, and a bank's is mostly somebody else's money.
  if (/\{money_in\}/.test(text) && MONEY_WORDS.test(prose)) errors.push(`calls deposits and payments revenue: ${prose.match(MONEY_WORDS)[0]}`);
  if (p.passThrough && /\b(bank\w*|deposits?)\b/i.test(prose)) errors.push('calls pass-through money a bank or deposits');
  if (p.passThrough && /\b(earn\w*|revenue|income|turnover|takings|profit\w*|made|took in|sales)\b/i.test(prose)) errors.push('boasts about money that only passed through');
  if (!p.streakLive && /streak|\{streak_days\}|\brun\b/i.test(text) && /\b(still|and counting|ticking|going strong|keeps going)\b/i.test(prose)) {
    warnings.push('the firm\'s streak is over, but the line may say it is running');
  }
}

/** What the model is told about a rejected firm line. Fixed wording, so nothing the model wrote is sent back. */
export const FIRM_FEEDBACK = [
  [/mentions a shop/, 'spoke of shops, but the firm runs none'],
  [/profit or loss/, 'spoke of profit or loss, which cannot be known from these figures'],
  [/credits the reader/, 'said the reader made or earned the money, but it is the firm\'s money'],
  [/speaks as the firm/, 'used we or our (write "your firm" instead)'],
  [/calls deposits/, 'called deposits and payments sales, revenue or earnings'],
  [/boasts/, 'boasted about money that only passed through the firm'],
  [/a bank or deposits/, 'called money that only passed through the firm a bank or deposits (say it passed through or was handled)'],
];
