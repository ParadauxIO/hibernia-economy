const PROXY_HEADERS = ['x-envoy-external-address', 'x-forwarded-for', 'x-forwarded-host', 'x-forwarded-proto', 'x-real-ip', 'forwarded', 'via'];

/**
 * Whether a request reached this pod without passing through the gateway or the
 * ingress, which is how a probe or an operator inside the cluster arrives. Every
 * request that comes through the gateway carries at least one of its forwarding
 * headers, and the gateway sets them itself, so a client cannot remove them.
 * Anything else, or anything carrying an `x-envoy-*` header, is treated as external.
 */
export function isInternalRequest(headers: Headers): boolean {
  if (PROXY_HEADERS.some((name) => headers.has(name))) return false;
  for (const name of headers.keys()) if (name.startsWith('x-envoy-')) return false;
  return true;
}
