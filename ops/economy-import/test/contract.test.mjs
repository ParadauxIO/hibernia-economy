// The importer relies on details of the Treasury plugin, which is written in
// Java and cannot be imported here. If one of these fails, Treasury changed and
// lib/ledger.mjs has to follow.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { ISSUER, startingBalanceKey } from '../lib/ledger.mjs';

const source = (path) => readFileSync(new URL(`../../../treasury/src/main/java/io/paradaux/treasury/${path}`, import.meta.url), 'utf8');

test('Treasury pays a starting balance under the key an imported balance takes', () => {
  assert.ok(source('services/impl/LedgerServiceImpl.java').includes('Idempotency.sha256("starting-balance:" + playerUuid)'));
  assert.equal(startingBalanceKey('11111111-1111-4111-8111-111111111111').toString('hex'), '97615aca3b1c0bedf9f7b4ba0243b74127faaec517ac7b3f9187c5958bf4ab64');
});

test('Treasury protects the account the import issues money from', () => {
  assert.ok(source('internal/utils/TreasuryConstants.java').includes(`INGEST_ACCOUNT_NAME = "${ISSUER}"`));
});

test('Treasury labels a wallet with its owner\'s UUID', () => {
  assert.match(source('services/impl/AccountServiceImpl.java'), /buildPersonalAccount[\s\S]{0,300}\.displayName\(ownerUuid\.toString\(\)\)/);
});
