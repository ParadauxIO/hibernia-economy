/**
 * A route parameter as text. Next has already percent-decoded it once, so a
 * literal `%` that is not part of an escape makes a second decode throw. Such a
 * value is kept as it came: it names nothing, and the page answers 404.
 */
export function decodeParam(raw: string): string {
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}
