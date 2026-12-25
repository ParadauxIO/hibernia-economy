import { expect, it } from 'vitest';
import { decodeParam } from '@/lib/util/decodeParam';

it('decodes a normal value and keeps one with a stray percent sign', () => {
  expect(decodeParam('Acme%20Ltd')).toBe('Acme Ltd');
  expect(decodeParam('100%x')).toBe('100%x');
  expect(decodeParam('%')).toBe('%');
});
