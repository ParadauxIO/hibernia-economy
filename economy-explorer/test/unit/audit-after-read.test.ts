import { describe, expect, it, vi } from 'vitest';
import { readAfter } from '@/lib/auditAfter';

describe('readAfter', () => {
  it('returns what the read returns', async () => {
    expect(await readAfter(async () => ({ a: 1 }))).toEqual({ a: 1 });
  });

  it('logs at error level and returns null when the read fails', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    expect(await readAfter(async () => { throw new Error('db down'); })).toBeNull();
    expect(error).toHaveBeenCalled();
    error.mockRestore();
  });
});
