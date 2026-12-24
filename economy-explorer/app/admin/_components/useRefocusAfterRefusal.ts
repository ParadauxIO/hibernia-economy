import { useLayoutEffect, useRef } from 'react';

/**
 * A button is disabled while its request runs, and Chrome then drops keyboard
 * focus to the page. When the request is refused, focus returns to the button.
 * This is a layout effect so that focus is back in the same commit that shows
 * the refusal. A passive effect runs a moment later, and until then the refusal
 * is on screen with focus still on the page.
 */
export function useRefocusAfterRefusal(error: string | null) {
  const button = useRef<HTMLButtonElement>(null);
  useLayoutEffect(() => { if (error && document.activeElement === document.body) button.current?.focus(); }, [error]);
  return button;
}
