---
title: TreasuryAPI
order: 5
description: In-game API-key, website-linking, password-recovery and Explorer access commands.
---

# TreasuryAPI

The **TreasuryAPI plugin** issues credentials for the REST API and connects your
Minecraft identity to the website. It is separate from the Treasury Java API
library used by plugins. The base command is `/treasuryapi`; use
`/treasuryapi help [page]` for permission-filtered help.

## Personal and business keys

| Command | Purpose |
|---|---|
| `/treasuryapi personal issue` | Issue a token for your personal account. |
| `/treasuryapi personal list` | List your personal key IDs and states. |
| `/treasuryapi personal reissue <keyId>` | Replace the token for your key; the old token stops working. |
| `/treasuryapi personal revoke <keyId>` | Permanently revoke your key. |
| `/treasuryapi business issue <firmName>` | Proprietor: issue a token scoped to the whole firm, including its live linked accounts. |
| `/treasuryapi business issue <firmName> <accountId>` | Proprietor: issue a token restricted to one linked Treasury account, including subaccounts. |
| `/treasuryapi business list` | List business keys you issued, plus the active business keys of firms you currently own, including keys a previous proprietor issued. |
| `/treasuryapi business list access` | List keys for firms you are employed at; listing does not reveal tokens or grant management rights. |
| `/treasuryapi business reissue <keyId>` | Reissue a business token after ownership/management checks. |
| `/treasuryapi business revoke <keyId>` | Revoke a business key after ownership/management checks. |

These commands require a player sender. Tokens are shown once, valid for 180 days,
and never stored for retrieval. Personal/account and business/firm or business/account scope still
apply even if the issuer has website staff permissions. Follow
[Using the economy API](/docs/guides/api) for requests and safe retries.

## Government keys

| Command | Purpose |
|---|---|
| `/treasuryapi government issue <accountId>` | Issue a key for exactly one active government account. |
| `/treasuryapi government list` | List government keys you issued. |
| `/treasuryapi government reissue <keyId>` | Rotate your key while preserving its account scope. |
| `/treasuryapi government revoke <keyId>` | Permanently revoke your key. |

The release flag `treasury.government_api_keys` is **off by default**. Deploying
V53 only registers it; enable it explicitly in **Admin → Feature flags** after
compatible plugins and REST API deployments. Missing flags/providers fail closed.

While off, issuance, in-game reissue and government-token REST authentication are
unavailable (`404 FEATURE_DISABLED` for valid government tokens). Issuer listing
and in-game revocation remain available, as do admin revocation/invalidation.
Deliveries to webhooks created through a government API key stay pending
without consuming attempts; they resume from the queue when enabled again.
Government webhooks set up in the Explorer are not affected. Other key types keep working. Changes
propagate through the shared flag cache; already-admitted work may finish.

Issuance and in-game reissue also require `treasuryapi.government.issue`, default
`false` even for operators. Keep this permission ungranted to production government
roles. The issuer must also be a member or authorizer of the active government
account, directly or through a group. List and revoke use
`treasuryapi.government.list` and `.revoke` (default `true`), limited to your own keys.

Government keys debit only their designated account, read only its private
transaction history/feed, and subscribe only to its webhooks. Membership in other
accounts cannot expand this scope. Public reads such as balance lookups remain
available. Tokens last 180 days; REST rotation preserves scope. Revocation is
terminal. Existing transfer authorization and balance checks still apply.
Staff can set [per-payment and daily limits](/docs/guides/government-api-keys)
on each key. Rotation preserves both limits and spending.

## Website identity

| Command | Purpose |
|---|---|
| `/treasuryapi ui link <code>` | Preview the website login that generated the five-minute code. Links nothing. |
| `/treasuryapi ui link confirm <code>` | Link your Minecraft UUID to the website identity that generated the code. Only confirm a code you generated yourself. |
| `/treasuryapi ui resetpassword` | Show instructions for resetting your already-linked website password. |
| `/treasuryapi ui resetpassword confirm` | Show the browser recovery instructions (legacy alias). |
| `/treasuryapi ui recover <code>` | Read the browser recovery confirmation warning. |
| `/treasuryapi ui recover confirm <code>` | Approve your browser request, then choose a password on the website. |
| `/treasuryapi ui sync` | Reconcile your LP-derived web access immediately. |

These are player-only and operate on the authenticated sender, not a supplied
username. [Password recovery](/docs/guides/using-the-explorer#recover-your-website-password)
requires server configuration and a unique existing link; it needs no email.

## Staff access recovery

| Command | Purpose |
|---|---|
| `/treasuryapi ui user add <role> <player>` | Assign an existing configured Explorer role. |
| `/treasuryapi ui user remove <role> <player>` | Remove the direct assignment; other grant paths may remain. |
| `/treasuryapi ui user list <player>` | Inspect the player's Explorer roles. |

Trusted console can run these. `treasuryapi.ui.user` is a privileged in-game
recovery authority; a website role cannot replace this node. Stored permissions
remain authoritative even for a role named `admin`.

## Permission nodes

Every command needs `treasuryapi.command` (default `true`). Each personal/business
operation also needs `treasuryapi.personal.<action>` or
`treasuryapi.business.<action>` (`issue`, `list`, `reissue`, `revoke`), all default
`true`; business `list access` uses `.list`. Resource/ownership checks still apply.

`treasuryapi.ui.link`, `treasuryapi.ui.sync` and `treasuryapi.ui.resetpassword`
default to `true`; `treasuryapi.ui.user` defaults to `op`. Explicit denials apply.
There is no player SERVICE-key issuance or TreasuryAPI reload command.
