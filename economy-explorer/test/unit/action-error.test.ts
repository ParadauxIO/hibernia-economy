import { describe, expect, it, vi } from 'vitest';
import { actionError } from '@/lib/actionError';

describe('actionError', () => {
  it('passes through messages the action or the API wrote', () => {
    expect(actionError(new Error('Player not found.'))).toBe('Player not found.');
    const api = Object.assign(new Error('Name taken.'), { name: 'TreasuryApiError', code: 'EXISTS', status: 409 });
    expect(actionError(api)).toBe('Name taken.');
  });
  it('hides database and network errors behind the fallback', () => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
    const db = Object.assign(new Error("Table 'economy.secret' doesn't exist"), { code: 'ER_NO_SUCH_TABLE', errno: 1146, sqlState: '42S02' });
    expect(actionError(db)).toBe('Request failed. Try again later.');
    expect(actionError(Object.assign(new Error('connect ECONNREFUSED 10.0.0.5:3306'), { code: 'ECONNREFUSED' }), 'Save failed.')).toBe('Save failed.');
    expect(actionError(new Error('wrapped', { cause: db }))).toBe('Request failed. Try again later.');
    expect(actionError('text')).toBe('Request failed. Try again later.');
  });
});
