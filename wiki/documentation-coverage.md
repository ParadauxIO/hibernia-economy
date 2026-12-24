# Explorer documentation coverage (PAR-498)

Initial audit baseline: `develop` **99c7a0b5a07d5c509952c2f94bc394e52c164770**,
verified against the remote branch on 2026-10-20. Realty was checked at
**95eba03c1041f57e79f9f0a659d9d392d0f2ddab** (release 2.0.0), the revision the
repository pinned at the time, not its newer upstream head. The pin has since
moved to 2.7.0 and the Realty pages were re-audited against it; see
[Realty re-audited at 2.7.0](#realty-re-audited-at-270--24-december-2026).
Tracking: [PAR-498](https://app.taskl.ie/w/paradaux/issues/PAR-498).

This is a source-to-documentation review. It does not certify production tenant
configuration or execute the operational actions described. Rates/defaults are
labelled as such; published Treasury rates use the existing live blocks.

## Main-to-develop follow-up

The follow-up explicitly compares `main`
**36d7d90aa9e9eb1e4e193051f215a37dec1c0cbc** (also the merge base) with
`develop` **2c80bfc3d8c1de13b1dbc35236153446e423d865**, 528 commits ahead.
Commit history, changed command routes, application pages, configuration and
operational changes were cross-checked against the source coverage map below.
Related features share a guide/reference section; internal refactors, dependency
updates and test-only changes do not need individual player documentation pages.

| Develop additions/changes | Documentation destination |
|---|---|
| Economy command, personal/firm sales, notifications, export links, firm chat/spy, firm baltop | Treasury/Business references; business setup and configuration |
| Firm aliases, name filtering/reservation/release, account reconciliation and creation failure handling | Firm-shop/setup guides; Business reference/configuration; incidents |
| PlaceholderAPI balances and Java firm/account resolution | Business configuration; API guide's plugin integration section and linked Java API notes |
| Finder, previews, custom items, stock/capacity, WorldEdit/FAWE, legacy import and retained add-ons | ChestShop guide/reference/configuration; cutover and incident procedures |
| Latest native finder parity (PAR-496): search aliases/completion, inspector, full candidate ranking, console resync, preview resize | ChestShop reference and configuration; incidents |
| Configurable web roles/groups, LP sync, account relationships, password recovery | Roles; permissions; Explorer guide; TreasuryAPI reference; credentials runbook |
| Transaction counterparties and latest account-based transaction-detail access | Explorer guide; roles; administration and incident procedures |
| Explorer overview/wealth/taxation, UTC aggregation/local timestamps, market activity/catalogue/comparison, mobile directories | Using the Explorer; tax guide; Treasury configuration |
| Public baltop/tax/market APIs, firm-scoped tokens, feed/idempotency, webhooks, SERVICE admin writes and rate limits | API/webhook guides; TreasuryAPI reference; credentials/services/admin procedures |
| Tax/payroll reloads, allocation, AFK and government fine notifications | Tax/salaries guides; Treasury/Business configuration; operator commands/incidents |
| Pinned Realty 2.0 parties, leases, tax rules, subregions, modules and preview format | Realty guide/reference/configuration and upgrade runbook |
| Schema changes, deployment bundle, coordinated rollout and four-database staging refresh | Release/recovery runbook and linked repository deployment procedures |

This pass corrected an additional stale price-cap claim (the upstream ChestShop
price-limit/discount systems were removed), clarified explicit fine destinations,
added Java API discovery, and incorporated the finder and transaction-access
changes merged after the initial baseline. The follow-up changes are documentation
only. Before PR creation, the branch was rebased onto `2c80bfc` and the local
application checks below were repeated. New upstream game behavior was checked
against its source, not exercised against a deployed game server.

## Coverage map

All 35 pre-existing Markdown pages were read. Section indexes, overview and FAQ
were checked for navigation/discovery as well as content. The source areas below
are the maintenance points when changing a corresponding feature.

| Feature / source of truth | Explorer documentation |
|---|---|
| Treasury commands, `plugin.yml`, `AccountResolver`, account access services | Getting started; Treasury reference; government guide/admin access; operator commands; accounts/permissions/glossary |
| Treasury tax/salary configs, `TaxCommand`, cycle scheduler, balance/source-income services and salary task | Tax and salaries guides; Treasury configuration; operator commands; incidents |
| `Business` command handlers, roles/account access, name filter, tax allocator, PlaceholderAPI/chat integrations | Business setup/accounts/hiring/shop guides; Business reference/configuration; Explorer administration; incidents |
| `TreasuryAPICommand`, UI/password/key handlers, plugin config/permissions | TreasuryAPI reference; Explorer linking/password guide; API guide; access and credentials; service configuration |
| ChestShop command handlers/configuration, `EconomyServiceImpl`, finder and import/recovery services | ChestShop guide/reference/configuration; firm shop guide; incidents and cutover links |
| Pinned Realty (2.7.0) command registrations and `paper-plugin.yml` permission defaults, shipped `settings.yml`/`taxes.yml`/`fees.yml`, `PropertyTaxPolicy` and `PropertyTaxListener`, party names and rights (`PartyResolver`, `ActorContext`, `RegionRights`), set/lease routing, sale fees and settlement, plot access sync, preview capture, the migration list and the 2.0.0 to 2.7.0 release notes | Property guide; Realty reference/configuration; Realty operations and upgrades; incidents |
| Explorer page routes, SQL/services, `lib/auth/policy.ts`, relationship checks, role/group services and admin actions | Using the Explorer; roles; Explorer administration; webhook admin; runbook |
| REST controllers/services, issuer rate-limit interceptor, idempotency checks and webhook dispatcher | API/webhook guides; access and credentials; service configuration; webhook incident procedure |
| `.env.example` files, Auth.js setup, `lib/treasury.ts`, mint script, `/healthz` and management configuration | Service configuration; access and credentials; daily operator checklist |
| Flyway workflows/migrations (through V36), `ops/money-invariants.sql`, release guide and staging refresh | Release and recovery; incidents; runbook |
| Docs renderer, fixed admin sidebar, page permission gate and sitemap tree | Public indexes/reference link; admin landing/sidebar links; docs unit/browser checks |

## Material corrections

1. **Tax configuration:** ChestShop percentages are read from its own `TAX_AMOUNT`
   and `SERVER_TAX_AMOUNT`; Treasury supplies collection/destination. Realty uses
   ordered per-rule formulas/exemptions and a cubic shipped catch-all, replacing
   the documented top-level/exponential model. Business allocates tax cents by
   largest remainder, not by folding all drift into the largest account.
2. **Operator commands:** removed nonexistent `tax trigger balance` and `find resync`
   instructions; corrected typed account arguments, ChestShop resync's all-world
   scope/work budget, and the unsupported RedProtect setting. Manual tax triggers use new
   timestamps and can charge again, despite deduplication of a single period.
3. **Permissions/privacy:** retired viewer means player, not global oversight;
   proprietor-only account management is distinct from ADMIN staff permissions;
   government authorizers still need management command rights. Staff/private
   data access and chat oversight are no longer described as owner/member-exclusive.
4. **Missing features:** password recovery, TreasuryAPI commands/config, firm-wide
   API key scope, firm baltop/chatspy, REST public market/tax/firm/feed and safe
   retries, finder aliases, and the current Realty parties/leases/subregions/modules/
   preview workflows are covered.
5. **Operations:** added the central runbook and linked service configuration,
   account/firm administration, credentials, incident, release/recovery and Realty
   upgrade procedures. Detailed existing export/restore/cutover procedures remain
   authoritative and linked rather than copied as divergent scripts.
6. **Examples and discovery:** corrected the API-base example that duplicated
   `/api/v1` on admin calls; guarded webhook signature comparisons against missing/
   wrong-length headers; use delivery IDs instead of transaction-only deduplication.
   New pages are reachable through the existing gated navigation.

## Keeping it current

### PR #2 follow-up — 26 October 2026

Reviewed PR #2 at head **177c1d4baa1999c4a7749f4ee01284d9687b3578** against
base **36d7d90aa9e9eb1e4e193051f215a37dec1c0cbc** (705 commits). The earlier
coverage map remains the baseline; the follow-up checked subsequent feature
history, existing site coverage and current implementations. The PR description
still describes V40/V41 global reservations, so the current migration set and
implementation take precedence over that stale release text.

| Feature/change since the earlier audit | Site coverage / action in this pass |
|---|---|
| Firm dashboard, staff/account lists and money forms | Existing Business reference; linked from new What's new page |
| Purchase confirmation, wildcard variations and quantity selection | Existing ChestShop guide/reference; surfaced in What's new |
| Hopper stock batching and custom-item discovery | Existing ChestShop configuration; no claim that hopper refreshes update market observations |
| Account-scoped business API keys and issuer limits | Existing API guide and TreasuryAPI reference |
| Known offline/Bedrock identities and linking | API ambiguity/UUID guidance and explicit Floodgate linking guidance |
| Disband concurrency/recovery and employment history | Added incomplete-payout/resume explanation to Business reference |
| Global namespace withdrawal | Corrected firm/account naming guides; documented retired V40/V41 and pre-V40 staging restore |
| Stable SYSTEM wallet identity | Added account concept and V42 release/rollback requirements |
| Settled purchase notification | Added event contract, receipt limits and consumer/Typewriter boundaries to API guide |
| Role provenance and Business/Realty sources | Existing role/provenance docs; added discovery from admin landing, roles and operator runbook |
| Estimated Vault bridge volume and historical sale linking | Added player-facing estimate explanation and separate backfill incident guidance; linked existing admin analytics page |
| Explorer request blocking | Existing service configuration documents proxy trust, IP/UA controls and effective settings |
| Java 25/Paper 26.3, versioned bundles and coordinated V42 cutover | Updated release page with runtime, manifest, migration range, rehearsal and credential requirements |
| Dependency/build/test changes and runtime secret loading | Existing repository build/CI/staging procedures remain authoritative; no separate player workflow |

The public `/docs/whats-new` page this pass added was removed on 2026-11-16
(PAR-567) once it had gone stale; the guides and references it linked to remain
the source of truth. Admin-only procedures remain
behind the existing permission gate. This pass changes documentation only and
does not deploy the site or execute migration/recovery procedures.

Validation: the existing documentation renderer/link/anchor checks, live-block
tests and sidebar permission/navigation tests passed (16 tests). These checks
render all site pages, including What's new; they do not exercise a live game
server or establish production release readiness.

For a command, permission, default, endpoint or migration change, update both the
player-facing explanation and affected operator procedure. Read commands and
implementations rather than relying on old comments or release-plan documents.
Submodule updates require checking their pinned revision's breaking changes too.
Avoid presenting example config as live tenant state. Validate destructive
procedures on isolated staging and record version-specific prerequisites.

`test/unit/docs.test.ts` renders every page and validates documentation links and
anchors, public tree coverage and admin sidebar targets. Existing sidebar tests
check `docs.admin.read`, including custom permission bundles. `test/e2e/docs.spec.ts`
checks player recovery/reference discovery and admin gating/navigation on desktop
and mobile. They do not replace source review for prose semantics or live game,
Keycloak, webhook, upgrade and disaster-recovery acceptance tests.

### Realty re-audited at 2.7.0 — 24 December 2026

[PAR-650](https://app.taskl.ie/w/paradaux/issues/PAR-650) moved the `realty`
submodule from 2.0.0 to 2.7.0 (**986d61a03055f11e8cf7d5c559a006257ad8afc3**) and re-audited the Realty pages
against that revision.

The two reflective integrations were re-read against it and still match:
`RealtyBackend.getRegionState` and `getRegionInfo`, the `RealtyBackend` service
registration, and the `titleHolderId`, `tenantId`, `endDate` and
`terminationEffectiveDate` accessors. `titleHolderId` is null when a firm,
account or group holds the title, so a region membership source then
contributes no title holder; the roles page now says so.

The property guide, Realty reference, Realty configuration and Realty operations
pages now describe 2.7.0. The incident, roles, glossary and configuration
overview pages were corrected where they described Realty. The audit applied
the 2.1.0 to 2.7.0 release notes and the `2.0.0..2.7.0` source diff to the pages
audited at 2.0.0, and checked each changed claim against the 2.7.0 source:
command registrations and flags, `paper-plugin.yml` permission defaults,
party-name resolution, the rights test behind each command, set routing,
extension caps, fees and levies, sale settlement and the holding account, plot
access sync, the property-tax listener, the shipped `settings.yml`, `taxes.yml`
and `fees.yml`, the migration list and the REST schema check.

This is a source review. Nothing was exercised against a running 2.7.0 server,
and the multi-release upgrade order on the operations page was assembled from
the release notes, not rehearsed.

| Realty change | Release | Pages updated |
|---|---|---|
| `--government`, `--business`, `--system` and `--group` flags replaced by `gov:`, `bus:`, `sys:`, `grp:` and `plr:` name prefixes; a bare name shared by two parties is refused | 2.6.0, 2.7.0 | Realty reference; Realty configuration; Realty operations |
| Firms, government accounts and groups can hold titles and buy, bid and offer with `--as`; `/realty add` and `remove` take firms, firm roles, accounts and groups; plot access sync and `/realty sync` | 2.7.0 | Property guide; Realty reference; Realty configuration; Realty operations; incidents; roles; glossary |
| Property tax on plots held by accounts (`exempt-account-types`, `exempt-parties`) | 2.7.0 | Property guide; Realty configuration; incidents |
| Sale fees and levies (`fees.yml`, `/realty fee`, `/realty levy`), instalments held in a holding account, refunds on a missed deadline, payments that need staff | 2.3.0 | Property guide; Realty reference; Realty configuration; Realty operations; incidents |
| Offers off until the titleholder turns them on; `offer toggle` open to every player | 2.2.0 | Property guide; Realty reference; Realty operations |
| `/realty subregion delete`, `/realty rename`, `/realty redefine` and `/realty subregion redefine`; flags and signs redrawn on change; tags per region and world | 2.4.0 | Property guide; Realty reference; Realty configuration; Realty operations |
| Lease extension caps (`realty.leasehold.extensions.<n>`, `.unlimited`); an ended lease removes region members | 2.5.0 | Property guide; Realty reference; Realty operations |
| Schema 19 to 25 (V20 in 2.2.0, V21 in 2.3.0, V22 to V24 in 2.4.0, V25 in 2.7.0), each with its own upgrade order | 2.2.0 to 2.7.0 | Realty operations |

Where the upstream notes and the 2.7.0 code disagree, the pages follow the code:

| Upstream text | What the 2.7.0 code does |
|---|---|
| 2.7.0 release notes: a member of an account that holds a plot may take it off sale | `/realty unset price` routes with `SetRouter.HolderTest.DISPOSES`, which needs an authorizer. Only the backend call accepts a member. The pages say an authorizer sets or clears the price. |
| 2.7.0 release notes: a member may edit the plot's tags | The tag commands check the command permission and the tag's `realty.tag.<id>` node, not who holds the plot. The pages say tags are permission-only. |
| Shipped `fees.yml` comment: a levy tier follows the plots "the buyer or seller already holds" | `SaleFeeResolver` always counts the buyer's plots, including for a seller-paid levy. The pages say the buyer's count. |
| Shipped `fees.yml` comment: `authority-kind` may be `group` | `SaleFeeResolver.authorityKind` classes a group authority as the kind of its mapped account and never returns `GROUP`, so a levy limited to `group` matches no plot. The configuration page says so. |
| 2.3.0 release notes: a failed payout is retried every scheduler run, up to 24 times | `PAYOUT_RETRY_MINUTES = 60`: a failed payout or refund is selected again only once its last attempt is an hour old. The operations page says hourly, for about a day. |

The 2.7.0 release notes name a firm's authorizers and members by the `ADMIN`
and `FINANCIAL` bundles. That agrees with Business in this repository, which
derives them from `money.authorize` and `money.spend`
(`FirmAccountServiceImpl.expectedAccess`): `ADMIN` includes both and `FINANCIAL`
only `money.spend`. The pages give the per-action names and the bundles.

After the rewrite, two independent passes compared the Realty pages with the
2.7.0 source claim by claim, and each finding was checked against the source
before it was applied. They produced the last two rows above, the note on firm
bundles, and these corrections: the merge of shipped defaults into config files (it also runs on
`/realty reload` and refills an emptied list, confirmed against Configurate
4.2.0), property-tax warnings appearing at the cycle and not at reload, the
2.6.0 stray-`type` check, the downgrade guard, the rule that an account takes a
title only from one of its authorizers, and offers and auctions excluding each
other. The business accounts guide and the Business reference were corrected
where they said authorizer status matters only on accounts that require
authorization.

One behaviour is documented as found and looks unintended upstream:
`PropertyTaxListener` groups an owner's plots by WorldGuard region id without
the world, so two plots of one owner that share a name in different worlds are
taxed as one plot with their tags combined.

## Verification evidence

The implementation was checked locally on the audited baseline plus the PAR-498
changes. The 142 unit tests and 11 documentation sidebar component tests passed;
the documentation checks render all 43 pages and resolve their internal links
and anchors. Linked repository files were also checked against the local audited
revisions.

The production build and 10 Playwright documentation checks passed against a
disposable MariaDB fixture at `http://127.0.0.1:31498`, using desktop Chromium and
Pixel 7 emulation. They exercise public reference/recovery navigation, admin
navigation and reload, and denial of runbook content/navigation to anonymous,
player and moderator identities. No console/runtime errors or unexpected failed
requests were observed. These checks use the existing test authentication shim;
they do not exercise production Keycloak or real player accounts.

After rebasing onto `2c80bfc`, production build, typecheck, lint, all 152 unit tests,
11 sidebar component tests and 10 documentation browser tests passed. PR screenshots
compare an isolated `2c80bfc` admin landing page with the rebased documentation
build, using the same synthetic admin, viewport and theme; the new runbook is
shown separately.
