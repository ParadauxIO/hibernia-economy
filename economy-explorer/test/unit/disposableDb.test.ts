import { describe, expect, it } from 'vitest';
import { assertDisposableDb, disposableDbRefusal } from '../integration/disposableDb';

describe('assertDisposableDb', () => {
  it('rejects the unsuffixed production-style name', () => {
    expect(() => assertDisposableDb({ DB_HOST: '127.0.0.1', DB_NAME: 'economy' })).toThrow(/does not contain "test"/);
  });
  it('rejects an unset name', () => {
    expect(() => assertDisposableDb({ DB_HOST: '127.0.0.1' })).toThrow(/DB_NAME ""/);
  });
  it('rejects a remote host even with a test name', () => {
    expect(() => assertDisposableDb({ DB_HOST: 'db.example.net', DB_NAME: 'economy_test' })).toThrow(/not this machine/);
    expect(() => assertDisposableDb({ DB_HOST: '10.0.0.5', DB_NAME: 'economy_test' })).toThrow(/not this machine/);
  });
  it('accepts a test name on loopback', () => {
    expect(disposableDbRefusal({ DB_HOST: '127.0.0.1', DB_NAME: 'economy_test' })).toBeNull();
    expect(disposableDbRefusal({ DB_HOST: 'localhost', DB_NAME: 'economy_test_names' })).toBeNull();
    expect(disposableDbRefusal({ DB_NAME: 'economy_test' })).toBeNull();
  });
});
