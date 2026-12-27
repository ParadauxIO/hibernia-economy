import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { RecapCards } from '@/app/admin/wrapped/RecapCards';
import type { Recap } from '@/lib/wrapped';

// A recap screen is drawn like Treasury's dialog: a card per screen, a colour per style.
const recap: Recap = {
  v: 1,
  screens: [
    { title: 'Your 2026 Wrapped', lines: [[{ t: 'Hello, ' }, { t: 'Ada', s: 'hl' }, { t: '.' }]] },
    { title: 'Money in', lines: [[{ t: '$10,507', s: 'money' }, { t: ' came in ' }, { t: '(5 paydays)', s: 'muted' }], [{ t: 'Open for business.', s: 'strong' }]] },
  ],
};

describe('RecapCards', () => {
  it('draws one titled card per screen, in order', () => {
    render(<RecapCards recap={recap} />);
    expect(screen.getAllByRole('heading', { level: 3 }).map((h) => h.textContent)).toEqual(['Your 2026 Wrapped', 'Money in']);
    expect(screen.getByText('Screen 2 of 2')).toBeInTheDocument();
  });

  it('gives each style its own class and leaves plain text unwrapped', () => {
    render(<RecapCards recap={recap} />);
    const classes = ['Ada', '$10,507', '(5 paydays)', 'Open for business.'].map((text) => screen.getByText(text).className);
    expect(new Set(classes).size).toBe(4);
    expect(classes.every((c) => c.length > 0)).toBe(true);
    expect(screen.getByText('Ada').parentElement?.textContent).toBe('Hello, Ada.');
  });

  it('shows markup in a segment as the literal text it is', () => {
    render(<RecapCards recap={{ v: 1, screens: [{ title: 'T', lines: [[{ t: '<red>Shop <b>x</b>', s: 'hl' }]] }] }} />);
    expect(screen.getByText('<red>Shop <b>x</b>')).toBeInTheDocument();
    expect(document.querySelector('b')).toBeNull();
  });
});
