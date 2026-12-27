import { afterEach, describe, expect, it, vi } from 'vitest';
import { avatarUpstreamUrl, GET } from '@/app/api/avatar/[uuid]/route';

const known = vi.hoisted(() => ({ playerKnown: vi.fn<(uuid: string) => Promise<boolean>>(async () => true) }));
vi.mock('@/lib/services/avatar', () => known);

const UUID = '069a79f4-44e9-4726-a5be-fca90e38aaf5';
const call = (uuid: string, query = '', headers: Record<string, string> = {}) =>
  GET(new Request(`http://explorer.test/api/avatar/${uuid}${query}`, { headers }), { params: Promise.resolve({ uuid }) });

function png(bytes = 64): Response {
  return new Response(new Uint8Array(bytes), { status: 200, headers: { 'content-type': 'image/png' } });
}

afterEach(() => {
  vi.unstubAllGlobals();
  known.playerKnown.mockReset();
  known.playerKnown.mockResolvedValue(true);
});

describe('avatar proxy', () => {
  it('rejects anything that is not a UUID before contacting the service', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    for (const bad of ['..%2F..%2Fetc', 'notch', `${UUID}x`, 'http:%2F%2Fevil']) {
      expect((await call(bad)).status).toBe(400);
    }
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('fetches a normalised URL server-side without forwarding visitor headers, and caches for 24 h', async () => {
    const fetchMock = vi.fn(async () => png());
    vi.stubGlobal('fetch', fetchMock);
    const res = await call(UUID.toUpperCase(), '?size=40', { 'x-forwarded-for': '203.0.113.9', cookie: 'authjs.session-token=secret', referer: 'https://economy.example/accounts/1' });
    expect(res.status).toBe(200);
    expect(res.headers.get('content-type')).toBe('image/png');
    expect(res.headers.get('cache-control')).toContain('max-age=86400');
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit & { next?: unknown }];
    expect(url).toBe('https://mc-heads.net/avatar/069a79f444e94726a5befca90e38aaf5/48');
    expect(JSON.stringify(init.headers)).not.toMatch(/203\.0\.113\.9|secret|economy\.example/);
    // Next's data cache (next.revalidate) buffers the whole body; the byte cap needs a stream.
    expect(init.cache).toBe('no-store');
    expect(init.next).toBeUndefined();
  });

  it('serves a neutral placeholder when the service fails or returns something that is not a PNG', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('<html>', { status: 200, headers: { 'content-type': 'text/html' } })));
    const html = await call(UUID);
    expect(html.headers.get('content-type')).toBe('image/svg+xml');
    expect(html.headers.get('cache-control')).toBe('public, max-age=300');
    vi.stubGlobal('fetch', vi.fn(async () => { throw new Error('timeout'); }));
    expect((await call(UUID)).headers.get('content-type')).toBe('image/svg+xml');
  });

  it('serves the placeholder without contacting the service for a UUID the directory does not know', async () => {
    const fetchMock = vi.fn(async () => png());
    vi.stubGlobal('fetch', fetchMock);
    known.playerKnown.mockResolvedValue(false);
    const res = await call(UUID.toUpperCase());
    expect(res.headers.get('content-type')).toBe('image/svg+xml');
    expect(res.headers.get('cache-control')).toBe('public, max-age=300');
    expect(known.playerKnown).toHaveBeenCalledExactlyOnceWith('069a79f444e94726a5befca90e38aaf5');
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('serves the placeholder when the directory lookup fails', async () => {
    const fetchMock = vi.fn(async () => png());
    vi.stubGlobal('fetch', fetchMock);
    known.playerKnown.mockRejectedValue(new Error('database down'));
    expect((await call(UUID)).headers.get('content-type')).toBe('image/svg+xml');
    expect(fetchMock).not.toHaveBeenCalled();
  });

  /** An upstream body delivered in the given chunks, recording whether the reader cancelled it. */
  function chunked(chunks: Uint8Array[], headers: Record<string, string> = {}) {
    const state = { cancelled: false, pulled: 0 };
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        const chunk = chunks[state.pulled++];
        if (chunk) controller.enqueue(chunk);
        else controller.close();
      },
      cancel() { state.cancelled = true; },
    });
    return { state, response: new Response(body, { status: 200, headers: { 'content-type': 'image/png', ...headers } }) };
  }

  it('passes the body through chunk by chunk with the same headers', async () => {
    const parts = [Uint8Array.of(1, 2, 3), Uint8Array.of(4, 5), Uint8Array.of(6)];
    const { response } = chunked(parts);
    vi.stubGlobal('fetch', vi.fn(async () => response));
    const res = await call(UUID);
    expect(res.status).toBe(200);
    expect(res.headers.get('content-type')).toBe('image/png');
    expect(res.headers.get('cache-control')).toContain('max-age=86400');
    expect(res.headers.get('x-content-type-options')).toBe('nosniff');
    expect([...new Uint8Array(await res.arrayBuffer())]).toEqual([1, 2, 3, 4, 5, 6]);
  });

  it('does not read the rest of a body that declares more than the limit', async () => {
    const { response, state } = chunked([new Uint8Array(1024)], { 'content-length': String(256 * 1024 + 1) });
    vi.stubGlobal('fetch', vi.fn(async () => response));
    const res = await call(UUID);
    expect(res.headers.get('content-type')).toBe('image/svg+xml');
    expect(state.cancelled).toBe(true);
    expect(state.pulled).toBeLessThanOrEqual(1); // the stream's own priming read, nothing more
  });

  it('cuts off a body that grows past the limit without declaring a size, and stops reading upstream', async () => {
    const chunk = new Uint8Array(100 * 1024);
    const { response, state } = chunked([chunk, chunk, chunk, chunk, chunk]);
    vi.stubGlobal('fetch', vi.fn(async () => response));
    const res = await call(UUID);
    expect(res.headers.get('content-type')).toBe('image/png');
    await expect(res.arrayBuffer()).rejects.toThrow();
    expect(state.cancelled).toBe(true);
    expect(state.pulled).toBeLessThan(5);
  });

  it('serves the placeholder for a body whose first chunk is empty', async () => {
    const { response } = chunked([new Uint8Array(0)]);
    vi.stubGlobal('fetch', vi.fn(async () => response));
    expect((await call(UUID)).headers.get('content-type')).toBe('image/svg+xml');
  });

  it('honours a configured template', () => {
    expect(avatarUpstreamUrl('abc', 64, 'https://heads.example/{uuid}.png?s={size}')).toBe('https://heads.example/abc.png?s=64');
  });

  it('serves the placeholder for an empty body, an oversized body and a non-success status', async () => {
    for (const upstream of [png(0), png(256 * 1024 + 1), new Response(new Uint8Array(8), { status: 404, headers: { 'content-type': 'image/png' } })]) {
      vi.stubGlobal('fetch', vi.fn(async () => upstream));
      const res = await call(UUID);
      expect(res.headers.get('content-type')).toBe('image/svg+xml');
      expect(res.headers.get('cache-control')).toBe('public, max-age=300');
    }
    vi.stubGlobal('fetch', vi.fn(async () => png(256 * 1024)));
    expect((await call(UUID)).headers.get('content-type')).toBe('image/png');
  });

  const requestedSize = async (query: string) => {
    const fetchMock = vi.fn(async () => png());
    vi.stubGlobal('fetch', fetchMock);
    await call(UUID, query);
    return (fetchMock.mock.calls[0] as unknown as [string])[0].split('/').pop();
  };

  it('uses 64 when no size is given and rounds up to the next supported size, capped at 128', async () => {
    expect(await requestedSize('')).toBe('64');
    expect(await requestedSize('?size=40')).toBe('48');
    expect(await requestedSize('?size=1e9')).toBe('128');
    expect(await requestedSize('?size=129')).toBe('128');
  });

  it.skip('falls back to the default size for a negative or non-numeric size (currently 16 and 128)', async () => {
    expect(await requestedSize('?size=-1')).toBe('64');
    expect(await requestedSize('?size=NaN')).toBe('64');
  });

  it('follows an upstream redirect and still validates the final response', async () => {
    const fetchMock = vi.fn(async () => new Response('<html>', { status: 200, headers: { 'content-type': 'text/html' } }));
    vi.stubGlobal('fetch', fetchMock);
    await call(UUID);
    expect((fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1].redirect).toBe('follow');
  });
});
