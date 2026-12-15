'use client';
// Copies a value (a link, an in-game command) and says so. With `link`, a path
// is resolved against the current origin so it copies as a full URL; otherwise
// the value is copied verbatim — in-game commands also start with "/" (PAR-603).

import { useState } from 'react';

export function CopyButton({ value, link = false, label, copiedLabel = 'Copied', className = 'btn btn-quiet', title }: {
  value: string;
  link?: boolean;
  label: string;
  copiedLabel?: string;
  className?: string;
  title?: string;
}) {
  const [status, setStatus] = useState<'idle' | 'copied' | 'failed'>('idle');
  const copy = async () => {
    const text = link && value.startsWith('/') && !value.startsWith('//') ? new URL(value, window.location.origin).toString() : value;
    try {
      await navigator.clipboard.writeText(text);
      setStatus('copied');
    } catch {
      setStatus('failed');
    }
    window.setTimeout(() => setStatus('idle'), 2_000);
  };
  return <>
    <button type="button" className={className} onClick={copy} title={title ?? value}>
      {status === 'copied' ? copiedLabel : status === 'failed' ? 'Copy failed' : label}
    </button>
    <span className="sr-only" role="status">{status === 'copied' ? `${copiedLabel}: ${label}` : ''}</span>
  </>;
}
