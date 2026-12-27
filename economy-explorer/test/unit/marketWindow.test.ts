import { expect, it } from 'vitest';
import { rankingWindow } from '@/lib/marketWindow';

it('covers the last 30 UTC days up to and including today', () => {
  expect(rankingWindow(new Date('2026-12-27T23:59:59Z'))).toEqual({ from: '2026-11-28', to: '2026-12-27' });
  expect(rankingWindow(new Date('2027-03-01T00:00:00Z'))).toEqual({ from: '2027-01-31', to: '2027-03-01' });
});
