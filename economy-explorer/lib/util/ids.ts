// Run-time checks for identifiers that arrive from a browser. A server action
// receives whatever its caller posts, so a parameter typed `number` can hold a
// string, an array or nothing at all. Check an id with these before it reaches
// a query or a request to treasury-rest-api.

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const DECIMAL_ID_RE = /^[1-9]\d{0,18}$/;

/** A row id held as a JavaScript number: a positive integer that a double represents exactly. */
export function isId(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
}

/** A row id held as decimal text, for BIGINT ids that a double may not represent exactly. */
export function isDecimalId(value: unknown): value is string {
  return typeof value === 'string' && DECIMAL_ID_RE.test(value);
}

/** A UUID in its dashed form, in either case. */
export function isUuid(value: unknown): value is string {
  return typeof value === 'string' && UUID_RE.test(value);
}
