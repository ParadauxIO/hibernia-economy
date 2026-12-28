'use client';
import { useState, useTransition } from 'react';
import type { AppActionResult } from '@/lib/developerApps/result';

/** Runs one server action at a time, keeping its error and audit note. */
export function useAction() {
  const [pending, start] = useTransition();
  const [error, setError] = useState<string | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const run = (action: () => Promise<AppActionResult>, onDone?: (result: AppActionResult) => void) => {
    setError(null);
    setNote(null);
    start(async () => {
      try {
        const result = await action();
        if (!result.ok) return setError(result.error ?? 'That did not work. Try again.');
        setNote(result.note ?? null);
        onDone?.(result);
      } catch {
        setError('That did not work. Reload the page and try again.');
      }
    });
  };
  return { pending, error, note, run };
}
