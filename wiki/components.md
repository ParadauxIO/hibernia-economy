# Components

Every project in the monorepo, what it's responsible for, and how it's put
together. For how they fit as a whole, see [architecture.md](architecture.md).

## JVM build topology

All JVM projects are part of **one** Gradle build (`settings.gradle.kts` at the
root includes them all). Group is `io.paradaux`, Java toolchain is 25, plugin
versions are centralized in the root `build.gradle.kts`. Cross-project
dependencies are wired with `project(...)` deps, so nothing resolves a sibling
from a published snapshot. See [build-and-test.md](build-and-test.md).

---

## `treasury/` — the ledger (Paper plugin)

The system of record. Owns the double-entry ledger, account lifecycle,
government accounts and fines, and tax.

- **Stack:** Paper API · Guice (DI) · MyBatis (annotation mappers) · HikariCP ·
  MariaDB · `hibernia-framework` (commands/config/i18n). Shaded into one plugin
  jar (Shadow), with bundled libs relocated under `io.paradaux.libs.*`.
- **Layering:** `commands/` & `events/` (thin entrypoints) → `services/` +
  `services/impl/` (all logic & transactions) → `mappers/` (SQL only). DI modules
  in `guice/`.
- **Key services:** `LedgerService` (all money movement — `transfer`, admin
  give/take/set, history), `AccountService` (CRUD, non-locking balance reads),
  `MembershipService` (members/authorizers), `GovService`, `BalanceTaxService`,
  `TaxApiImpl` + `TaxCycleRegistry`.
- **Balances** are maintained by **database triggers** into a materialized table,
  not by Java — so the plugin and the REST API can both post safely.
- **Vault** integration is optional (only wired if Vault is on the classpath).

### `treasury/treasury-api/` — public Treasury API (library jar)

The stable surface downstream code compiles against: `TreasuryApi`, `TaxApi`, the
`TaxCycleEvent`, and all model POJOs (`Account`, `LedgerTxn`, `TransferRequest`,
`AccountType`, `Page<T>`, …). Published as `io.paradaux:treasury-api`. **New public
types go here, never in the plugin root.**

Fine issuance/revocation and department-account administration remain internal
`GovService` operations (ADT-84). There is no published `GovApi`; adding one
requires a concrete consumer and an explicit contract for authorization and
transaction ownership. The five government/fine exceptions
(`FineNotFoundException`, `FineAlreadyRevokedException`,
`InsufficientFineFundsException`, `PrimitiveAccountException`, and
`GovAccountNotFoundException`) and their `TreasuryException` base now live in the
plugin's `io.paradaux.treasury.services.exceptions` package, outside the published
API jar. Their messages, payloads, causes, and command handling are unchanged.

This removes the old `io.paradaux.treasury.api.exceptions` classes and is a source
and binary compatibility break for consumers that imported them, even though no
published operation declared them. Such consumers must remove those imports and
rebuild; depending on the internal replacement package is not a supported API.
`TreasuryApi.getGovernmentAccountByName` continues to return `null` for a missing
account. The existing public models, including `GovernmentFine`, are unchanged.

---

## `business/` — companies (Paper plugin)

Finance command handlers share the injected `FirmGate` (ADT-103). It resolves
active firms, checks ownership or the requested permission, and sends the existing
missing-firm or permission-denied response before returning an empty `Optional`.
Cross-firm transfers use its resolved-firm check after destination validation to
preserve error precedence. Public deposits, public aggregate balances, and
`sales.configure` settings keep their separate access rules. Service-layer
authorization remains in place.

Firms/companies: creation, staff with custom roles and permissions, firm accounts,
sales, and per-firm tax — all money via `TreasuryApi`.

Firm creation takes a per-proprietor row lock in `firm_creation_lock` before any
validation queries and holds it through transaction commit/rollback. Concurrent
creates for the same owner (including across servers) therefore re-check the
ownership limit and cooldown after the previous create finishes. Different owners
can create concurrently; firm-name uniqueness remains enforced by the existing
unique index. Lock rows are retained after disband and must not be pruned while
writers are active. Deploy Flyway V34 before the updated Business plugin.

Firm creation is **not crash-safe across Business and Treasury** (ADT-92).
The firm, default roles/permissions, account link, and default-account update
share one Business transaction. Roles/permissions are written before Treasury
creation to reduce the orphan window, but Treasury commits independently. A
crash after Treasury commits its account and before Business commits can leave
an active BUSINESS account (possibly with owner membership/authorization) with
no firm or account link. Runtime exceptions inside the guarded creation block
attempt to archive the account; process death and a later transaction-commit
failure bypass that compensation. An archive failure is logged as requiring
manual cleanup.

The membership sweep below only visits committed links and **cannot repair these
creation orphans**. After an interrupted create, an operator must investigate
Treasury BUSINESS accounts against persisted Business links while firm creation
is quiescent across servers. An absent link during a running create is not proof
of an orphan. Verify ownership and balance before cleanup through Treasury's
supported operations; preserve funds and ledger history. Retrying creation does
not discover or re-link the earlier account. Durable provisioning/retry support
or a dedicated orphan reconciliation API remains future work.

- **Stack:** same shape as Treasury (Paper · Guice · MyBatis · HikariCP ·
  `hibernia-framework`). Libs relocated under `io.paradaux.business.libs.*`.
- **Layering:** `commands/` → `services/`(+`impl/`) → `mappers/`.
- **Depends on** `treasury-api` (compile/runtime) to move money, and registers its
  own API as a Bukkit service.
- **PlaceholderAPI** is optional. The bundled `business` expansion resolves
  `%business_firm_balance_<name>%` through `BusinessApi.firms()` and
  `FirmApi.getTotalBalance`, without direct mapper access. Values are served from a
  bounded per-name cache (30 s TTL, 500 names) refreshed on the Bukkit async scheduler,
  so they may lag by up to the TTL and a first server-thread render is empty (PAR-586).
  It persists across PAPI
  reloads and unregisters on disable. `:business:testWithoutPlaceholderApi` checks
  startup wiring with the optional API removed from the runtime classpath.

Firm-account membership is derived from the proprietor and current staff roles;
**Treasury is the access authority**. Business reconciles through Treasury's API,
whose individual mutations commit independently. The per-firm lock serialises
reconciliation only within one Business JVM; it provides no cross-process lock or
cross-plugin transaction.

`ReconcileAccountMembersJob` repairs membership asynchronously at startup and
every 1,200 ticks (about one minute). Each pass uses persisted live firm-account
links as its recovery worklist and re-reads roles and Treasury membership. This
full sweep deliberately replaces an exception-time `needs-resync` marker: it also
covers crashes before a marker could be saved, and Business transaction rollbacks
after Treasury has committed. A failed account is logged with its firm/account IDs
and does not block other accounts; it remains eligible on subsequent passes and
after restarts. Removed links and archived firms are skipped. Already-correct
membership produces no writes. Sweep cost scales with linked accounts and staff;
overlapping scheduled passes are skipped.

Recovery is eventual: stale access can persist until a successful pass, longer
during an outage. Immediate command-triggered sync still reports failures to the
caller. No Treasury API or schema upgrade is required for this repair.

Direct debits (PAR-557, default-off flag `business.direct_debits`, V54 and V57) let a
customer accept a mandate that a firm may debit their PERSONAL account into the
firm's default account. A mandate is either RECURRING (a fixed amount every
day, week or month) or ON_DEMAND (any charges while the period total stays within
the cap). Periods are UTC calendar periods, and all times come from the plugin
clock, never the database `NOW()`.

A collection happens in three steps:

1. `DirectDebitStore` locks the mandate row, checks its status and the cap, and
   commits a RESERVED `direct_debit_collection`. Concurrent charges therefore
   can't exceed the cap.
2. The service calls `TreasuryApi.transfer` with the customer recorded as
   authorizer, `plugin_system = business-direct-debit`, and a dedup key derived
   from the collection id. The customer's account authorization requirement is
   not bypassed.
3. The collection is settled as COLLECTED or FAILED.

`DirectDebitJob` runs every minute and does three things:

- It expires lapsed proposals.
- It re-drives reservations left RESERVED for more than 5 minutes. The dedup key
  collapses a transfer that already happened, so a crash never debits twice.
- It collects due recurring mandates from the database's `next_due_at`. Failed
  periods retry hourly, up to 3 attempts, and a mandate is suspended after 3
  consecutive missed periods. Missed periods are never backfilled.

Charging is available in game and over REST
(`POST /api/v1/direct-debits/{id}/charge`, documented in the Explorer API guide).
The REST path has its own reservation step, because `treasury-rest-api` has its
own transfer engine; Business then collects the reserved amount on its next job
pass.

### Tax cycles

`TaxCycleTask` fires one `TaxCycleEvent` per enabled cycle (daily, weekly,
monthly). Each run schedules the next one in a `finally` block, so a failure
while firing or reporting is logged at WARN and does not stop the cycle. The next
fire time is logged at WARN, which the shipped log level shows. Fire times are
computed from the clock at startup and are not stored, so a period that passes
while the server is down is not backfilled; consumers keyed on `periodStart`
should expect gaps.

### `business/business-api/` — public Business API (library jar)

`FirmApi`, `StaffApi`, `RolePermission`, and firm model types. Published as
`io.paradaux:business-api`. Consumed by ChestShop (and anything else that needs to
route money to a firm or check a staff permission).

#### Migrating to Business API 4 (ADT-106 / ADT-69)

Version 4 replaces the mutable public models with final, immutable value classes:
`Firm`, `FirmAccount`, `FirmEmployee`, `FirmPlayer`, `FirmRole`, and
`FirmRolePermission`. `FirmBalanceEntry` remains an immutable record. Existing
getter names are retained, but no-argument constructors and setters are removed.
Use the all-argument constructor when constructing a model (for example in a test);
use API operations for changes to stored business state.

`Firm.getProprietorUuid()`, `FirmEmployee.getPlayerUuid()`, `getAddedBy()`,
`getRemovedBy()`, and `FirmPlayer.getPlayerUuid()` now return `UUID`, not `String`.
Remove `UUID.fromString(...)` around these getters; call `toString()` explicitly
where text is needed. Nullable audit fields remain nullable. `FirmPlayer.getUniqueId()`
and `getPlayerUuid()` return null for missing or malformed directory UUIDs, preserving
the old tolerant player lookup contract. Invalid non-null firm/employee UUIDs fail
conversion instead of returning an invalid identifier.

The provider copies mutable internal MyBatis rows into snapshots. Later service
updates cannot change a previously returned model or list. Returned lists are
unmodifiable; copy them into an `ArrayList` if local list editing is needed. Fetch
again to observe new state. The `Player` elements of `getOnlineEmployees()` remain
live Bukkit objects; immutable result lists do not make Bukkit access thread-safe.

This is a source and binary break: rebuild and deploy Business, ChestShop,
TreasuryAPI, and external consumers together against API 4. Do not mix old and new
API jars or shade a private API copy into a consumer. Database schema and storage
formats are unchanged. Mutable rows now live only in the Business plugin's
`io.paradaux.business.internal.model` package and are not a supported public API.

The API defaults to `4.0.0-SNAPSHOT`, independently of the plugin calendar version.
Use `-PbusinessApiVersion=...` to select the API version; `-Pversion` still controls
the plugin bundle. Release CI publishes `4.0.0-<bundle-version>` so each API artifact
is tied to its corresponding plugin bundle. Snapshot CI publishes `4.0.0-SNAPSHOT`.

Account resolution (PAR-14) stays with the API that owns the relationship:

| Lookup | API |
|---|---|
| Player UUID → personal account ID | `treasury.getAccountByUUID(uuid)`, then `getAccountId()` (null if absent) |
| Player UUID → accounts by type | `treasury.getAccountsByTypeAndOwner(AccountType.BUSINESS, uuid)` |
| Account ID → player owner UUID | `treasury.getAccountById(id)`, then `getOwnerUuid()` (check for null account) |
| Firm ID → all linked account IDs | `business.firms().getAccountIds(firmId)` |
| Firm ID → configured default account ID | `business.firms().getDefaultAccountId(firmId)` |
| Account ID → firm ID / firm | `business.firms().getFirmIdByAccountId(id)` / `getFirmByAccountId(id)` |

Firm lookups exclude removed links but include archived firms' remaining links
(e.g. an incomplete disband). The list is empty for unknown/unlinked firms; singular
lookups return null when absent. Default lookup does not select a fallback account.
These are relationship reads, not permission or Treasury account-status checks.
A proprietor can own several firms, so filtering Treasury accounts by owner is not
a substitute for firm lookup. None of these reads creates an account; use
`resolveOrCreatePersonal` only when creation and starting-balance funding are intended.
It funds only an account it creates; an existing account is never funded, even at zero.
Within a compatible API major version, the default `getAccountIds` implementation
throws `UnsupportedOperationException`
rather than silently reporting an incomplete list. No migration is needed.

`FirmApi.resolveShopAlias(alias)` returns the Treasury account ID for a live firm's
shop alias, or null. Business owns alias persistence and proprietor-only management;
ChestShop resolves `A:alias` through this API, checks normal shop access, and keeps
that alias as the account's sign name. Its synthetic UUID still encodes the Treasury
account ID for payments. Aliases contain 1–12 ASCII letters only. Changing or clearing
an alias stops old signs from resolving; `firm_shop_alias_reservations` permanently
reserves each used name to its original account, so old signs cannot be redirected.
Reservation and current-alias updates share a transaction. Aliases are case-insensitive;
archived firms/accounts and removed links do not resolve. Apply migration
`V35__business_shop_aliases.sql` before deploying the updated Business and ChestShop
plugins together.

---

## `treasury-api-plugin/` — API-key issuer (Paper plugin)

Issues and manages the **JWT API keys** that authenticate callers of the REST API.

> ⚠️ This is **not** the `treasury-api` jar. The jar is the in-process Java API;
> this plugin mints HTTP credentials. Different things, similar names.

- **Stack:** Paper · Guice · MyBatis · `hibernia-framework`. Shadow jar with libs
  relocated under `io.paradaux.treasuryapi.libs.*`.

---

## `treasury-rest-api/` — REST service (Spring Boot)

A REST/HTTP surface over the ledger for tooling and integrations.

- **Stack:** Spring Boot · MyBatis (Spring Boot starter, annotation mappers) ·
  Bucket4j (rate limiting, Caffeine/Redis) · MariaDB. Built as a Spring Boot
  `bootJar` and shipped as a **Docker image** (Harbor registry, deployed via Argo
  CD). DI is Spring (constructor injection).
- **Layering:** `controller/` (DTOs, no logic) → `service/` (`@Transactional`) →
  `mapper/`. Auth, rate-limiting, and config live in their own packages
  (`security/`, `ratelimit/`, `config/`).
- Writes to the **same** ledger tables as the Treasury plugin — concurrency safety
  comes from the database owning balance maintenance.
- **Admin webhook mutators (ADT-230).** `PATCH /api/v1/admin/webhooks/{id}/active`,
  `/url`, `/secret` and `DELETE /api/v1/admin/webhooks/{id}` need a SERVICE token and
  exactly one query parameter: `ownerUuid=<uuid>` changes the subscription only if that
  owner has it, `anyOwner=true` changes it whoever owns it. Neither, both,
  `anyOwner=false` alone or a malformed UUID is `400 INVALID_PARAM`. A subscription of
  another owner answers `{affected: 0}`, the same as a missing one. The mapper has an
  owner statement and a fleet statement for each mutator; the service picks one from a
  `WebhookOwnerScope`. The Explorer sends one of the two on every call.

---

## `economy-flyway/` — the shared schema (Flyway)

The **authoritative** database schema for the whole economy. Every schema change is
a versioned `V<n>__*.sql` migration here. Treasury applies the bundled migrations
when the server starts; there is no migration workflow. See
[database.md](database.md#deploying-a-schema-change). Ships only `mysql-connector-j` on the Flyway classpath
(wire-compatible with MariaDB).

---

## `chestshop/` — sign shops (Paper plugin, vendored fork)

A fork of **ChestShop-3** that turns signs into automated shops, integrated with
Treasury and Business so a sale can pay a player or a firm.

- **Vendored fork:** DC-specific changes are expected; it's built here, not pulled
  from upstream.
- **Single Gradle module** (`chestshop/`, sources in `chestshop/src`) compiled against the **Paper 26.3** API,
  shaded straight to **`chestshop-<version>.jar`**. (Originally ported from Maven with the
  upstream multi-version adapter matrix — a 1.13.2-baseline core + seven
  `Spigot_*`/`Paper_*` adapter modules + an `assemble` module — but since DC runs
  one modern version, those were folded into the core and the extra modules removed.)
- **Dependencies:** no vendored jars are committed; third-party plugin APIs are
  resolved from the repositories declared in `chestshop/build.gradle.kts`.
- Compiles against `treasury-api` and `business-api` (resolved as local projects in
  the build). See [build-and-test.md](build-and-test.md) for the shading details.
- **Naming an item never writes to the item store.** `ItemCodeService.findItemCode`
  is read-only; `getOrCreateItemCode` and `encodeAndRegister` (and
  `ItemService.registerSignName` / `registerName`) store a row for an item with custom data.
  Four things use the creating calls: shop creation, the click-to-fill sign, `/iteminfo`
  (where players and staff get the name for a sign, an alias or a permission node) and a
  recorded sale (so an item sold through a wildcard shop keeps its own market key).
  `CustomItemResolver.registerString` is the custom-item half of those calls. Everything
  else (`/find`, wildcard matching, stock counts, inventory naming, trade messages,
  permission checks, shop records) uses the read-only ones. An item with no stored code is
  then named by its custom id or plain material (`ItemService.hasFallbackName` is true):
  that name is shared with other items, so it is never cached and is never used as a key
  (`/find` and market records append `ItemService.UNREGISTERED_KEY_MARKER`).
  Two limits apply to storing a new code (`ITEM_REGISTRATION_MAX_NEW_PER_MINUTE`, a per-player
  budget in `ItemRegistrationBudget`, and `ITEM_REGISTRATION_MAX_CODE_LENGTH` (default 131072 stored characters), a size cap in
  `ItemCodeService.storageOf`). `ItemService.claimRegistration` applies both and `/iteminfo`, shop
  creation and the click-to-fill sign call it; a recorded sale, `CustomItemResolver.registerString`
  and the legacy `ItemDatabase` call are not budgeted. Shop creation stores the code only after every
  other check has passed (`ShopCreation.getPendingItem`).
- **One item, one code (PAR-674).** A code is the row id of the item's stored text in `items.db`, and
  an item finds its code by that exact text. `StableItemRepresenter` therefore sorts the two parts
  Paper returns in a changing order: the components and every `hidden_components` list. At startup
  `ItemCodeService.migrateIfNeeded` rewrites the stored texts when the server's data version has
  advanced, and once for stores written before the order was fixed (`item-order` in the `version`
  file). It copies `items.db` to `items-before-<data version>.db` first, and rewrites nothing if that
  fails. A row that cannot be read in full is left as it was, because Bukkit would otherwise return
  the item without the unreadable part. If several rows hold the same item, the oldest id is its
  code; the others still resolve on signs.
- **Sign shorthands:** `ShorthandItemCodec` gives plain potions and single-enchant books
  a readable sign name (`Bk Sharpness V`, `Spl Healing II`) in place of a `#code`.
  `ItemServiceImpl` consults it after custom resolvers and configured aliases in `parse`,
  and in `queryString` only for sign-width requests. Configured code aliases still take
  precedence over shorthands. The unlimited-width name remains the market `item_key` and
  wildcard match target. Creation permissions use `ItemCodeService` directly so aliases
  and shorthands cannot hide item-specific denials.
  `ShopItemAuditService` (ADT-265) re-reads registered shop signs after the stored items are updated
  (`ItemCodeService.migrateIfNeeded` returns true) and reports rows whose resolved
  `MarketService.itemKeyOf` is a different item than the stored key (another code for the same item
  is not reported), without changing them: sign lines are
  read on the main thread in loaded chunks, parsing and keying run off it, and the pass ends after
  30 minutes. Until its registry snapshot is read, `MarketService.holdShopWrites` pauses sign-built registry
  upserts and `MarketResyncServiceImpl` pauses discovery; every path out of the audit's snapshot
  step releases the hold.
  Names are in code, not config,
  because a name is persisted on every sign that uses it;
  renaming one strands those signs. An item gets a shorthand only if
  `MaterialService.equals` matches it to the plain item the name parses back to, which
  is how `EXCLUDED_ITEM_ATTRIBUTES` (e.g. `repair-cost`) widens it. A new game version's
  potion or enchantment needs a table entry; until then it falls back to its `#code`,
  and `ShorthandItemCodecTest` fails on the missing name.
- **Trades run in stages, off the main thread (PAR-590).** A sign click is a main-thread
  event, but a trade's account resolution, funds check, ledger transfer, sales tax and
  market-sale write are database round-trips, so `TransactionService.submit` hands the trade
  back and forth instead of doing them inline:

  | Stage | Thread | Work |
  |---|---|---|
  | 1 | main | `prepare`, then the world checks (`TradeValidator.validateWorld`): sign, container, stock, space, permissions |
  | 2 | worker | the ledger checks (`validateEconomy`): owner wallet closed/missing, funds; the market's owner lookup |
  | 3 | main | the world checks again (the world moves on while stage 2 runs, and the shop must still match what was priced), the preview-confirmation gate, then the goods are taken out of their *source only* (`GoodsTransfer.take`, all or nothing: the shop's container for a buy, the client's inventory for a sell) and held by the trade; everything the money leg and the market row need from Bukkit is read here |
  | 4 | worker | `settleMoney` (transfer and sales tax; answers `SETTLED`, `REFUSED` or `UNKNOWN`), then the market sale write if it settled |
  | 5 | main | the ledger's answer decides who gets the held goods: `SETTLED` delivers them (`GoodsTransfer.deliver`), `REFUSED` gives them back to the source (`giveBack`), `UNKNOWN` leaves them out of both inventories and records them (`retainForReview`); then the post-trade reactions in the order `process` always ran them |

  The goods are held between stages 3 and 5, in neither party's inventory, so neither can change
  who gets them (ADT-232): a settled payment delivers them and a refused one returns them. Goods
  are never destroyed silently. What cannot be placed where it belongs (the buyer's inventory
  filled up, the shop's container filled up or is gone, the player left) is placed as far as it
  fits and the remainder is dropped at the player if the goods are theirs and they are online,
  and otherwise written to `trade_recovery` (`TradeRecoveryService.recordOutstanding`: the
  `reason`, who the items are `owed-to`, the exact `owed-items`, and the ledger dedup keys). An
  admin shop with no container keeps nothing for a sale and makes the stock for a buy, so it
  has nothing to return or deliver on that side. The ledger enforces funds atomically under a
  row lock, so the stage-2 funds check is a courtesy, not the guarantee. `EconomyService.settle`
  distinguishes a definite refusal (an unknown or identical account, a failed authorizer,
  `IllegalStateException("Insufficient funds")`) from any other failure, which may have come
  after the ledger committed (ADT-261): it retries once with the same `chestshop:settle:<tradeId>`
  dedup key, for which `LedgerServiceImpl.transferInternal` returns the committed transaction
  instead of posting again. Only a transaction id settles a retried payment: if the retry fails
  too, or the ledger refuses it (the first attempt may have committed and changed what the
  ledger checks, the payer's balance for one), the outcome is `UNKNOWN`: the goods are
  neither delivered nor returned, a `SETTLEMENT_OUTCOME_UNKNOWN` row holds them and staff settle
  the trade from the ledger. An exception the money stage did not classify is also `UNKNOWN`,
  and so is a database fault that rolls back before committing, because the plugin cannot tell
  it from one that came after. Held goods exist only in memory: there is no persistent pending-hold
  table, so a crash while goods are held writes no row, and staff reconcile from the ledger and the last
  world save. Every accepted click is its own trade, queued and run strictly in click order per shop (sign
  location) and per player: a trade starts its world checks only when every earlier trade of that
  player and of that shop has ended, so it sees the state they left (two buyers at one shop never
  oversell; the later one gets the normal out-of-stock message). Unrelated shops and players run in
  parallel. A player may have 8 trades waiting or running; a click beyond that is dropped silently,
  like the click throttle drops it. A player who quits drops their queued trades, and one who quits before the goods move ends the trade quietly. On shutdown, trades that never started are cancelled (the player is told) and in-flight ones drain.
  A trade belongs to the session that clicked (`LiveSession`): if that player left and came back
  before the goods were taken, the trade ends without trading. Goods already held are placed
  with whoever is online for that player when they are due, in the inventory they hold then. If
  nobody is, or the player is dead at that moment, goods owed to the player are written to
  `trade_recovery` for staff (an offline player's saved inventory is never written to, and a dead
  player's inventory does not outlast the respawn), while goods owed to the shop go back to its
  container as usual. A player who is dead when their trade reaches the goods stage is told it
  failed, and nothing moves. On disable,
  `TransactionService.shutdown` refuses new trades and waits (bounded) for those in flight,
  running their main-thread stages on the disabling thread because the Bukkit scheduler is
  gone, so a trade that is waiting for its final stage delivers or returns its held goods there.
  If the wait times out, each trade still in flight places the goods it holds by what is known
  of its money: a money leg that has not started is cancelled for good and the goods go back to
  their source (`RETURNED_TO_SOURCE`), as they do after a refusal; a settled one has them
  delivered (`DELIVERED`); one that has started and not answered, or answered `UNKNOWN`, has
  them recorded for staff and placed nowhere (`HELD_FOR_REVIEW`). The trade is then written
  to `trade_recovery`
  (`TradeRecoveryService.recordInFlight`: state, trade id, whether the goods were taken or the money
  settled, what became of the held goods (`goods-disposition`, one of the three values above or `PLACEMENT_FAILED`), the ledger txn id if one was reported, and the `chestshop:settle:<tradeId>` /
  `chestshop:tax:<tradeId>` dedup keys to look the legs up by). The trade id is chosen when the
  trade starts, so that row and the ledger name the same trade. `process`/`execute` remain as the
  synchronous form of the same trade.
  Treasury's `MarketApiImpl.recordSale` fires its synchronous `ChestShopSaleEvent` on the main
  thread even when called from a worker.
- **Previews validate through the same stages.** `PurchasePreviewService.preview`/`resize` use
  `TransactionService.validateStaged` (world checks on main, ledger checks on a worker, answer on
  main) and return a future the menus open from, so the confirm preview never reads the ledger on
  the main thread. A check counts as in flight for shutdown, a player has at most one check or
  trade in flight, and a check holds no shop. `MarketServiceImpl.classify` reads a business
  account's firm through `BusinessAccountService.firmIdOfAccount` (the immutable account-to-firm
  link, cached) rather than querying Business each time.
- **Shop-sign clicks are staged too.** `PlayerInteractListener` decides only from the world: for a valid
  shop sign it cancels the event at once, in every case (including the owner's sign edit, dye, sneak and
  left-click), then hands off to `ShopClickService`. On main it throttles and snapshots the sign lines,
  held item, sneaking and game mode; on a worker it reads who owns the shop, access (live, never
  cached), the closed-wallet flag and the owner account `prepare` needs; back on main, with the player
  online, near and the sign unchanged, it reopens the sign editor, applies the dye, opens the chest,
  refuses, or calls `prepare`/`submit`. Clicks run through their own `TradeFlights` (per player and per
  shop) and a click leaves it only after its trade is queued, so trades reach the trade queue in click
  order. `PurchasePreviewService.preview`/`confirm` read access the same way (`confirm` now returns a
  future). Still synchronous on main: sign/chest break protection (`SignBreakService`,
  `PhysicsBreakListener`, ...), which must decide at once, the auto-item-fill permission check
  (`hasPermission`), and cold local SQLite lookups.
- **Main-thread database reads that remain (not staged).** Local SQLite
  (`users.db`/`items.db`) lookups behind `AccountService` and `ItemCodeService` also run on
  the main thread on a cache miss. Command argument binding (`FirmPlayerResolver.resolve`)
  stays authoritative and queries on the command thread; only tab completion is served from memory.

---

## `economy-explorer/` — explorer + user docs (Next.js)

The public web surface and the player/admin documentation site. It never writes
the ledger, balances, accounts or firms; its direct writes are limited to its own
`explorer_*` tables and the `feature_flags` rows (see [architecture.md](architecture.md#the-read-side)).

- **Stack:** Next.js (App Router) · npm · MySQL (read) · Redis. Dockerized;
  multi-tenant by config.
- **Layering:** Server Component pages (`app/**/page.tsx`) for reads → `lib/sql/*`
  (Kysely query functions, pure DAL). Route handlers (`route.ts`) are limited to a few groups: auth
(`app/api/auth`), health and metrics (`/healthz`, `/metrics`), avatar, search and
entity previews, CSV/dataset exports (`app/api/export`, firm financials and
government report exports), the docs helpers (`app/api/docs`), the viewer
endpoint, and the government listing.
- **Docs:** the user guide lives in `economy-explorer/docs/` (Markdown) and is
  served at **`/docs`** by `app/docs/[[...slug]]/page.tsx`. This is the canonical
  player/admin documentation.
- The **only** non-JVM project; it stays on its own npm toolchain rather than being
  forced into Gradle.

---

## `realty/` — property *(git submodule)*

Land and property: buying, renting, offers, and auctions. Maintained in its own
upstream repository (the DemocracyCraft changes were merged upstream) and consumed
here. Not part of the root Gradle build; integrates via the economy APIs at runtime.

## `hibernia-framework/` — the framework *(git submodule)*

The shared foundation the Paper plugins are built on: Brigadier-based annotation
commands (`@Command`), type-safe configuration (`@ConfigurationComponent` +
`ConfigurationLoader`), and i18n (`Message`, MiniMessage). Published as
`io.paradaux:hibernia-framework`; lives in its own repository.

---

### A note on the submodules

`realty/` and `hibernia-framework/` are **git submodules**. They are absent from a
plain checkout until initialised, and the root build consumes them as published
`io.paradaux:*` artifacts rather than building them from source. If you need them
locally:

```bash
git submodule update --init --recursive
```

Each pointer sits on a release tag. `hibernia-framework` follows the `hibernia`
version in `gradle/libs.versions.toml`: move the pointer to that version's tag in
the same change that bumps the catalog, so the source you read, or publish for
`-PuseMavenLocal`, is the source of the artifact the build resolves. `realty` has
no version in the catalog, because the plugins reach it by reflection at runtime,
so it stays on Realty's latest release. When it moves, re-check the reflective
contracts in `RealtyRegionValidator` and `RealtyGroupMembers`, and the Realty pages
listed in [documentation-coverage.md](documentation-coverage.md).

### Taxation dashboard

`/economy/taxation` is an SSR aggregate view (PAR-92) behind sign-in and
account link: it is not in the anonymous allow-list in
`economy-explorer/lib/auth/routeAccess.ts` (`isPublicExplorerPath`). The anonymous
pages are `/`, `/players`, `/firms` and `/accounts` (page 1 only), the sign-in and
link flows, the avatar, viewer, unfurl and docs routes, and the health, metrics and
static assets. Everything else needs a signed-in, linked viewer.

The service (`lib/services/taxation.ts`) reads the daily account rollup
(`explorer_rollup_account_day`, V43) through `lib/sql/taxation.ts`. Each row carries
V38's `tax_kind` (personal, corporate, income or sales), or `fine` when the
transaction is a recorded government fine or its revocation, so the query no
longer matches writer plugin and message text. Results are cached for 5 minutes
by `memo`, keyed by the date range and the rollup's last `updated_at`, so new
collections show on the first request after the next rollup tick. The query
starts from the government accounts and reads each one's primary-key range of
days. The Tax API's `taxType` is not stored in the ledger. Fine collections and
refunds are linked through `government_fines.txn_id` and `revoke_txn_id`; each
posting is counted once even with duplicate historical fine records. Refunds
belong to their settlement period. The result has no payer IDs, transaction IDs or
reasons.

Live rates use the public PAR-80 REST contract at `/api/v1/config/tax`, via
`TREASURY_API_BASE_URL` (with or without its `/api/v1` suffix). No admin token is
sent. Rate reads have a three-second timeout and a separate 60-second SWR cache;
an absent endpoint, invalid section or failed request renders that section as
unavailable without breaking ledger aggregates. No migration or PAR-80 merge is
required for the dashboard; published rates appear when that endpoint is deployed.

### Treasury reload concurrency

The injected salary, balance-tax and source-income-tax configuration objects are
stable holders of immutable `Snapshot` records. Parse with `prepareReload` before
publishing; retain `snapshot()` once per operation when reading multiple fields.
`ConfigReloadServiceImpl` validates YAML and prepares all three candidates before
publishing any. Invalid manual settings leave all three previous snapshots intact.
The salary interval remains pinned to the startup timer. `SalaryService.Payroll`
carries the funding account alongside the payment plan across the async boundary.
Tax destination caches include the account name so a reload cannot reuse an ID
resolved for a different configured account.

The annotation-driven framework components still use the existing in-place reload
for Guice compatibility; their fields are volatile for visibility. They do not
provide a multi-field snapshot or a transaction spanning messages, logging and all
configuration components. The snapshot guarantee above is per manual configuration.

### Explorer timestamps (PAR-40)

Render event instants with `components/LocalTimestamp.tsx` in both server and
client components. It uses a UTC server/hydration snapshot, then detects the
browser's IANA timezone without a cookie or request-specific layout. Pass a
`Date` or ISO timestamp with an explicit offset. `fmtTs` defaults to UTC and
accepts an explicit timezone for pure formatting.

Daily SQL aggregates remain UTC buckets: `fmtDate` and activity calendar date
arithmetic must stay in UTC, rather than shifting already aggregated dates
into the browser's zone. Daily charts label this distinction.

### Explorer money, cache and request dedupe (PAR-535)

- **Money is exact.** `lib/money.ts` parses DB decimal strings to integer cents
  (`bigint`), sums them, and formats them; `fmtAmt`/`fmtAmtFull` delegate to it.
  Never add amounts with `parseFloat` or `Number`. `toNumber` and `ratio` exist
  only for chart coordinates and percentages.
- **`memo(key, windowMs, producer, { maxStaleMs, lockMs, persistMs })`** in `lib/cache.ts`
  is stale-while-revalidate with a bounded L1 (5,000 entries, about 64 MiB).
  A value older than `maxStaleMs` (default 60 windows) is recomputed before it
  is served, falling back to the old value only if that recompute fails. Cold
  misses take a Redis lock: one pod computes and the others poll for its result
  until the lock TTL (default 20 s) ends. Failures are never stored. Redis
  keeps an entry for `persistMs`, default four times `maxStaleMs` (at most 7
  days); give keys built from caller-chosen values (typeahead text, search
  terms, pages, custom ranges) a short one.
- **Request dedupe.** `lib/auth/access.ts` exports React `cache()` wrappers of
  `findAccount`, `canReadAccount`, `findFirmByDisplayName`, `findFirmById`,
  `isFirmMember` and `hasFirmFinancialAccess`. Pages import those rather than
  the raw `lib/sql` functions. Check many accounts at once with
  `readableAccountIds(viewer, ids)`, not a `canViewAccount` loop.
- **Keyset cursors.** `lib/pagination/cursor.ts` encodes `(timestamp, id)` as
  an opaque base64url token for Newer / Older pagination on unbounded feeds.

### Explorer chrome: navigation, account menu, palette (PAR-536)

- **One nav model.** `lib/nav.ts` declares the six top-bar sections (Economy,
  Directory, Market, Government, Investigate, Docs), their pages and their
  visibility rules. The top bar, the section nav under it, the phone menu, the
  command palette and `Breadcrumbs` all read it. The chrome infers the active
  section from the path, so pages never declare it and never render section
  tabs (`SectionTabs` is a deprecated no-op). A new page under an existing
  section prefix is highlighted automatically; a new page that should appear in
  the section nav is one entry in `NAV_SECTIONS`.
- **Viewer on the server.** The root layout awaits the React-cached
  `getViewer()` and passes `lib/services/nav.ts` `chromeViewer()` (a
  `lib/viewerSnapshot.ts` `ViewerCtx`) to `ViewerProvider`; `useViewer()`
  reads it. `/api/viewer` returns the same snapshot and is used only by
  `refreshViewer()` (back/forward-cache restores). The Government entry needs
  `government.read.all`, or `government.read` plus a GOVERNMENT account in the
  viewer's ReBAC scope (`lib/sql/nav.ts`, using `/gov`'s own
  `governmentRelationship` predicate, memoised per player for 60 s). The
  account chip's balance is the sum of the PERSONAL accounts the player owns,
  memoised for 30 s and streamed behind Suspense. Both are presentation only.
- **Breadcrumbs.** `components/Breadcrumbs.tsx` is a server component. Put it
  first in an entity page, above `PageHeader`:
  `<Breadcrumbs section="/firms" items={[{ label: firm.name, href }, { label: account.name }]} />`.
  `section` supplies the leading crumbs from `lib/nav` (Directory › Firms).
- **Command palette.** `components/CommandPalette.tsx`, mounted once by the
  layout, opened by ⌘K / Ctrl+K, `/`, or `openPalette()`. Entities come from the
  `searchPreview` server action (200 ms debounce, two-character minimum, stale
  results discarded through an `AbortSignal`); pages and actions from
  `components/CommandPaletteEntries.ts`; recents from `localStorage`.
- **Logout** ends the Keycloak session too: `logoutAction` clears the Auth.js
  cookie, then redirects to the IdP's `end_session_endpoint` with `client_id`
  and `post_logout_redirect_uri` (`lib/auth/endSession.ts`). No ID token is
  stored, so Keycloak asks the user to confirm.

### Explorer metrics and Server-Timing (PAR-531)

`instrumentation.ts` sets up Prometheus metrics (`lib/metrics.ts`) in the Node
runtime. It also starts the rollup worker through `lib/rollup/start.ts`.
`/metrics` serves them only with `Authorization: Bearer $METRICS_TOKEN`; without
the token, or with no token set, it returns 404. The Grafana dashboard is
`economy-explorer/ops/grafana/economy-explorer.json`, and the measured
baseline is `economy-explorer/ops/perf-baseline.md`.

| Metric | Labels | Source |
|---|---|---|
| `explorer_db_query_seconds`, `explorer_db_queries_total` | `fn`, `outcome` (`ok`, `error`, `timeout`) | Kysely plugin and `log` hook on `db` |
| `explorer_cache_requests_total`, `explorer_cache_refresh_seconds` | `key_prefix`, `result` | `memo()` in `lib/cache.ts` |
| `explorer_render_seconds`, `explorer_render_db_queries` | `route` (pattern), `kind` (`document`, `rsc`, `prefetch`) | HTTP server hook in `lib/requestTiming.ts` |
| `explorer_request_errors_total` | `route`, `type` | `onRequestError` |
| `explorer_unfurl_cards_total` | `page`, `agent`, `outcome` (`new`, `repeat`, `exhausted`, `unavailable`) | `recordCard` in `proxy.ts`; see link unfurls below |
| `explorer_unfurl_pages_total` | `page`, `agent` | `anonymousUnfurl` in `proxy.ts` |
| `explorer_unfurl_budget_used`, `explorer_unfurl_budget_limit` | none | gauges set from the budget's Redis reply |

- **Query labels.** `fn` is the name of the function that called `.execute*()`,
  taken from the call stack. Server output is therefore built unminified
  (`experimental.serverMinification: false`).
  - Write DAL queries as named functions that call `.execute()` themselves; the
    label then needs no extra code.
  - Wrap a query in `withQueryLabel('name', () => …)` when it runs from an
    anonymous callback or shared helper.
  - Unlabelled queries fall back to `sql:<verb>:<first table>`.
  - Another Kysely instance, such as a worker pool, gets the same metrics with
    `new Kysely({ dialect, ...kyselyMetrics() })`.
- **Cache keys** must start with a constant name before the first `:`. That
  prefix becomes `key_prefix`.
- **Server-Timing** (`total`, `db;dur=…;desc="n queries"`, `cache;desc=hit|miss`)
  is written when Next sends the response head. Pages stream behind the root
  `loading.tsx`, so it covers only the work done before the first byte.
  - Streamed sections show up in `explorer_render_seconds` and
    `explorer_render_db_queries`, which are measured to the last byte.
  - `db;dur` is the sum of query times, so it can be larger than `total` when
    queries run in parallel.

### Explorer link unfurls

Pasting an explorer link into Discord (or another chat) shows a preview card,
as bait to sign in. Crawlers can't sign in, so `proxy.ts` treats them apart.

- **Tag page.** An anonymous `GET` from a known crawler (`lib/unfurl.ts`) for a
  page any linked account can see gets a bare page of Open Graph tags instead of
  the `/access` redirect. Every string on it comes from the URL, so it holds no
  machine-readable data. Browsers, and gated pages (transactions, sales, firm
  financials and members, `/me`, `/admin`, `/gov`), still redirect.
- **Card.** The tags point at the page's `opengraph-image`, which draws what a
  linked account would see: balances, account types, prices, economy headlines.
  Any anonymous client may fetch it. The market cards use the `unguarded*`
  loaders in `lib/services/market.ts`; `test/unit/unfurlCards.test.ts` fails if
  anything other than a card imports them.
- **Budget.** `lib/unfurlBudget.ts` caps how many *distinct* pages get a live
  card per day per tenant (`UNFURL_CARDS_PER_DAY`, default 200, one Redis set).
  Fetching a page already carded that day is free. Past the cap, or with Redis
  down, the proxy serves `/unfurl/card`, which shows only the name from the URL.

**Spotting bulk generation.** Every anonymous card request is counted and logged
(`kind: "unfurl-card"`, with `page`, `outcome`, `used`, `limit`, `ua` and `ip`).
The Grafana row *Link unfurls* charts outcomes, clients and budget use. Alerts
are defined in the deployment repository's Prometheus rules
(group `economy-explorer-unfurl`, routed to Discord with `team: economy`):

| Alert | Fires when |
|---|---|
| `EconomyExplorerUnfurlBudgetHigh` | over 80% of the day's budget is spent (real unfurls use a handful of slots) |
| `EconomyExplorerUnfurlBudgetExhausted` | a card was refused in the last 15 minutes |
| `EconomyExplorerUnfurlUnknownClient` | over 20 new pages' cards in an hour went to a client that isn't a known crawler |
| `EconomyExplorerUnfurlBudgetUnavailable` | the budget couldn't be checked for 15 minutes, so every card is data-free |

To find the client: the app's `ip` field is empty unless `BLOCK_TRUST_ENVOY` is
set. The request gateway logs the client IP for every request:
`sum by (ip) (count_over_time({namespace="production", app="economy-explorer-request-gateway"} | json | kind="request_gateway" | path=~".*/opengraph-image" [1h]))`.
Block an offender with the request-blocking rules in the deployment configuration.

### Explorer tables, search and filter chips (PAR-534)

Every table moves to one system (redesign spec §5.5). The accounts directory
(`app/accounts/page.tsx`) is the reference implementation.

- **Schema.** `defineTable` in `lib/tables/core.ts` declares a table once:
  filter fields (`enum`, `money`, `number`, `date`, `entity`, `text`,
  `boolean`), sortable fields, the default sort, quick filters and paging.
  `lib/tables/accounts.ts` is the example. It is plain data, so a server page
  can pass it to the client `FilterBar`.
- **URL state.** `?q=…&f=field:op:value&sort=-field&page=2`, one `f` per chip.
  `parseTableState(searchParams, table)` never throws: unknown fields, bad
  operators and malformed values are dropped. `tableHref` / `serializeTableState`
  write the canonical form back. Money is parsed from typed shorthand (`10k`,
  `$1,500`) into exact cents through `lib/money.ts`.
- **SQL.** `lib/sql/tableState.ts` turns the state into Kysely fragments
  (`compileTableState`) or applies it to a select builder (`applyTableState`).
  A typed column map must cover every declared filter and sort; only declared
  fields compile and every value is bound. Money compares as
  `CAST(? AS DECIMAL(19,2))`.
- **UI.** `DataTable`, `TableEmpty` and `TablePager` come from
  `@democracycraft/design-system/table` (server-rendered table, real links for
  sorting and rows, `aria-sort`, phone layout). `components/FilterBar.tsx` is
  the client search box, chips, quick filters, Columns menu and summary line;
  its filter editors open in the shared `Popover` (`/popover`).
- **Every filter must be index-backed or cheap.** Check the plan with `EXPLAIN`
  before offering a filter on a large table; if it needs an index, add a Flyway
  migration in the same PR or drop the filter.

### Explorer search, exports and big feeds (PAR-540)

- **Search.** `lib/services/search.ts` owns the rules; `lib/sql/search.ts` the
  queries. The typeahead (`searchPreview` and `searchSuggest` in
  `lib/actions/search.ts`, and `GET /api/search/preview` for the ⌘K palette,
  which can abort it) is prefix-only on name indexes, 2+ characters, and cached
  60 s per `(type, prefix)` under the `search-typeahead` memo key. `/search` adds
  contains matches on the small sets only: non-personal account names, firms and
  traded item keys. Player names stay prefix-only.
- **Keyset feeds.** `/transactions` and `/chestshop/sales` page on
  `(timestamp, id)` with `lib/sql/keyset.ts` and `lib/tables/feed.ts` (Newer,
  Older, jump to date), and count no further than 1,000. Each query is driven off
  one index chosen from the filters, with one ordered, LIMITed branch per chip
  value under a `UNION`; the comment above "Transaction explorer" in
  `lib/sql/ledger.ts` lists the drivers. Filters with no index (amount, account
  types, message or item text, price) only scan a bounded window
  (`lib/tables/scanWindow.ts`), and per-row checks are written as
  `(SELECT 1 … LIMIT 1) = 1`, because MariaDB may materialize an `EXISTS` as a
  semi-join over the whole history.
- **Full exports.** `GET /api/export/<dataset>?<page URL state>&format=csv|ndjson|json`
  streams up to 100k rows. The route handles sign-in, the per-viewer rate limit
  (10 a minute, Redis), the audit record (action `export`) and the row cap. To add a
  dataset, create `lib/export/datasets/<id>.ts` calling `defineExport` (the
  pattern is in the header of `lib/export/registry.ts`), add one import line to
  `lib/export/datasets/index.ts`, and pass `exportHrefs(id, state, table)` from
  `lib/export/href.ts` to the page's `ExportMenu`. `authorize` must repeat the
  page's own permission check.

### Business and Realty Explorer membership sources

TreasuryAPI reconciles optional per-group Business and Realty bindings independently
of LuckPerms. See [group reconciliation](group-reconciliation.md) for configuration,
lease expiry, provider contracts and deployment order (PAR-101).

### Business API-key account scope (PAR-448)

`/treasuryapi business issue <firmName> <accountId>` stores both `firm_id` and
`account_id` and signs both `firm` and `acc` claims. A null business `account_id`
retains legacy firm-wide access. The verifier requires an exact match between the
optional account claim and the persisted scope. Rotation retains both claims.
Transfers, history/feed, account listing and renaming enforce the account restriction
and current firm linkage. Firm-wide management requires a key without an account
restriction. Account-scoped webhooks store only the selected account as their
subscription scope so they cannot match sibling accounts. No schema migration is
required; the existing nullable columns support both scopes.

### Structured payout categories (PAR-554)

Payout purpose comes from the originating operation's `plugin_system`, not a memo,
recipient name, account label or manually chosen command argument. The public
`PayoutCategory` enum maps `treasury-salary` to `EMPLOYEE` and `realty-auction` to
`AUCTION_PROCEEDS`, case-insensitively. Unknown and mixed-purpose sources remain
null. A generic `realty` payment is not necessarily an auction; a payment from
`BusinessPlugin` is not necessarily employee pay.

Realty uses `realty-auction` for partial and final auction bid settlements. Rentals,
purchases and refunds retain `realty`. This uses the existing eight-argument
`TransferRequest` API and works with older Treasury versions; install the matching
Realty change to identify new auctions. No historical Realty transactions are
reclassified by parsing their descriptions.

`LedgerTxn` and `TransactionEntry` derive the category on read. REST history,
cursor feeds and webhooks expose its name as `payoutCategory`; CSV appends
`payout_category`. Existing salary history is classified immediately without a
migration or data rewrite. Explorer maps incoming `realty-auction` flows to Auction
proceeds and outgoing flows to Property, retaining its internal-transfer and tax
precedence. Its source-key rollups need no rebuild.

SYSTEM wallets preserve plugin identity through `system_plugin_key`, but production
wallets serve both receipts and payments. Their type or editable display name does
not prove employee pay or auction proceeds; no new routing wallets are created.

### Treasury API immutable snapshots (ADT-87)

Treasury's account, balance, membership, transaction, fine and sales result models
are immutable value objects. Their existing `get…` and `is…` accessors and
all-argument constructors remain available. Public setters and no-argument
constructors have been removed. Use a builder for new values, or `toBuilder()` /
`with…` to create a replacement:

```java
Account updated = account.toBuilder().displayName("New name").build();
treasury.updateAccount(updated);
```

Creating a replacement does not update Treasury; submit it through the existing
API operation. Previously returned snapshots stay unchanged. `LedgerTxn` copies
its deduplication key on construction and access; `SalesSummary` copies both
leaderboard lists and exposes unmodifiable lists (null lists become empty).
These guarantees also apply to builders and `with…` methods.

This is a **breaking Java API change**, scheduled for the **3.0 major release**.
Recompile integrations that construct or modify these models; replace no-arg plus
setter initialization with builders, and retain the returned value from `with…`.
Consumers that only read existing getters keep the same source interface. Do not
publish this change as a 2.x release or mix old setter-based plugins with the new
API. Database schema and HTTP payloads are unchanged.

MyBatis uses constructor mappings for immutable query results. Insert parameters
hold generated IDs in the internal `GeneratedKey` class; mapper insert helpers
return the ID, and services construct a new snapshot with it. Sales totals use an
internal eight-column record before the service adds the leaderboards.

### Government API keys (PAR-521)

The default-off `treasury.government_api_keys` release flag (V53) gates issuance,
rotation, REST authentication and delivery to government webhooks created via API keys.
Explorer-created subscriptions keep delivering. Missing providers
or keys fail closed. Listing/revocation and admin invalidation remain available;
queued webhooks pause without consuming attempts and resume when enabled.

The API-key plugin issues `GOVERNMENT` keys with a required `account_id` and no
`firm_id`, using the existing schema. In-game issue and reissue require both
`treasuryapi.government.issue` (default false, including operators) and
member or authorizer access to the active government account. Treasury
checks direct and group membership through `MembershipService.canSpend`.
Issuers can list and revoke their own keys even after losing spend access.

REST verification requires an exact positive integer account claim matching the
persisted scope. Transfers and webhooks use that account; transaction reads must
not fall back to issuer membership. Public reads retain their existing policy.
Rotation retains scope and revocation is terminal. V58 adds optional per-payment
and daily ceilings, transaction attribution and key history. See
[government key oversight](government-api-keys.md) for enforcement and rollout.

### Vault account redirects

`account_redirects` (V2) maps a Minecraft UUID to the GOVERNMENT account that
Vault uses for it. The Explorer's **Admin → Account redirects** tool
(`/admin/account-redirects`) lists the rows, the personal wallet each redirected
UUID still has, and the player/government name clashes that have no redirect.
Operator instructions are in `economy-explorer/docs/admin/account-redirects.md`.

- **One writer.** The Explorer reads the table and never writes it. It sends
  changes to `treasury-rest-api`, which validates and stores them:
  `PUT /api/v1/admin/account-redirects/{playerUuid}` with
  `{accountId, note, expectedAccountId}`, and
  `DELETE /api/v1/admin/account-redirects/{playerUuid}?expectedAccountId=N`.
  Both need a SERVICE token and are hidden from the OpenAPI document. Both return
  `{previous, current}`.
- **Stale writes are refused.** `expectedAccountId` is the target the operator
  saw, or null to create. A create over an existing row returns
  `409 REDIRECT_EXISTS`. A change or removal of a row that now points elsewhere
  returns `409 REDIRECT_CHANGED`, and of a row that is gone
  `404 REDIRECT_NOT_FOUND`. A new target must be an active GOVERNMENT account
  (`404 ACCOUNT_NOT_FOUND`, `400 INVALID_REDIRECT_TARGET`). Keeping an archived
  target is allowed, so its note can still be edited.
- **Retiring the player name.** `POST /api/v1/admin/account-redirects/{playerUuid}/retire-player-name`
  with `{expectedAccountId, expectedName}` sets the player's `economy_players.current_name`
  to `HEX(player_uuid_bin)` (the "no name" placeholder) and returns
  `{playerUuid, accountId, retiredName}`. It needs a SERVICE token and an existing redirect to
  `expectedAccountId`. The player's row is kept and `last_seen` is not changed. It answers
  `409 PLAYER_NAME_CHANGED` when the player no longer holds `expectedName`, and
  `409 PLAYER_NAME_NOT_SHARED` when that is not the name of a GOVERNMENT account
  `expectedAccountId`. The Explorer offers it on **Admin → Names** for linked rows
  (`lib/services/name-retire.ts`, audit action `player.name.retire`) and needs
  `account_redirects.manage`. The player takes the name back by joining again, until the
  name namespace is enforced by a Treasury release that keeps a linked name retired.
- **Permissions.** `account_redirects.read` shows the tool.
  `account_redirects.manage` changes redirects and is as powerful as
  `account.transfer`: the redirected Minecraft account can then spend the
  government account through Vault. V67 grants both to the `admin` role only.
  V67 adds permission rows and nothing else, so it has no release flag. Until it
  is applied nobody holds the permissions and the tool stays closed.
- **Review before save.** `reviewAccountRedirect`
  (`lib/services/accountRedirects.ts`) resolves the typed name or UUID and
  returns the player, the target and the personal wallet for the operator to
  confirm. The save sends the resolved UUID, not the typed text. Wallet balances
  are returned only to viewers with `account.read.all`.
- **Audit.** Each change writes `account_redirect.create`, `.update` or
  `.delete` to `explorer_audit` with target type `account_redirect`, the UUID as
  target id, and `{accountId, note}` before and after.
- **Propagation.** Treasury used to load `AccountRedirectCache` once, on first
  use. `AccountRedirectRefreshTask` now reloads it asynchronously every 30
  seconds and keeps the previous set when a reload fails. A server on an older
  build applies a change at its next restart. Native TreasuryApi callers name
  accounts by id and never consult redirects.
- **Queries.** The clash list probes `uq_economy_players_name` once per active
  government account (`name_lower = LOWER(display_name)`). Under the tables'
  case-insensitive collation it matches the rows that Treasury's
  `current_name = display_name` matches. Placeholder names (the 32-hex UUID) are
  ignored, as in `AccountMapper.hasGovernmentNameCollision`.

## Cached balance displays (PAR-595)

Treasury provides `%treasury_balance%` (e.g. `1234.50`) and
`%treasury_balance_commas%` (`1,234.50`) when PlaceholderAPI is installed.
Both use the same UUID-keyed display cache and preserve Vault's government
redirect and name-collision rules. They never perform SQL or wait for a worker,
including on cold requests. An unloaded balance renders blank; a successfully
loaded missing account renders `0.00`. These are display values, not payment checks.

A background pump runs each second, refreshing requested entries after five
seconds. Balance reads are batched in groups of at most 256; account resolution
still performs the existing collision checks per player on the worker. Errors
retain previous values and retry after five seconds. Entries expire after a
minute without requests; capacity is 2,048 UUIDs. Requests beyond capacity return
blank until space becomes available. Shutdown cancels the pump and clears state.

Plugins such as ChestShop can obtain the same cache via Bukkit's service manager:
`load(BalanceDisplayApi.class)`, then `getCachedBalance(uuid)`. The nullable result
means no snapshot is available yet. Treasury registers this service even without
PlaceholderAPI. Existing Treasury/Vault transaction APIs remain live.

Business already supplies `%business_firm_balance_<name>%`, with its existing
30-second background-refresh cache.

Apply `ops/placeholder-balances/par-595-display-config.patch` from the server
root together with the new Treasury jar. It changes TAB and CustomNameplates
balance displays only. DeluxeMenus and MyCommand payment conditions continue to
use their existing values. Preview with `git apply --check <patch-path>`; revert
with `git apply -R <patch-path>` if rolling the plugin back. Do not reload these
configs before installing the matching Treasury jar.
