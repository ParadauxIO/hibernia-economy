// Server-safe derived metrics (no React, no browser APIs). Mirrors the
// helpers in treasury-ui/src/explorer/lib.tsx.

export type DeltaDirection = 'up' | 'down' | 'flat';

/** Gini coefficient. 0 = equality, 1 = full concentration. */
export function gini(values: number[]): number {
  const v = values.filter((x) => x > 0).slice().sort((a, b) => a - b);
  const n = v.length;
  if (n === 0) return 0;
  let cumulative = 0;
  let weighted = 0;
  v.forEach((x, i) => {
    cumulative += x;
    weighted += x * (i + 1);
  });
  if (cumulative === 0) return 0;
  return (2 * weighted) / (n * cumulative) - (n + 1) / n;
}

/** Top-X% share. */
export function topShare(values: number[], topFraction: number): number {
  const v = values.filter((x) => x > 0).slice().sort((a, b) => b - a);
  const total = v.reduce((s, x) => s + x, 0);
  if (total === 0) return 0;
  const take = Math.max(1, Math.ceil(v.length * topFraction));
  const head = v.slice(0, take).reduce((s, x) => s + x, 0);
  return head / total;
}

// ── OHLC bucketing for ChestShop sample feeds ─────────────────────────────

export interface Candle {
  bucketStart: Date;
  open: number;
  high: number;
  low: number;
  close: number;
  volume: number;
}

export type CandleInterval = '1h' | '4h' | '1d' | '1w';

const INTERVAL_MS: Record<CandleInterval, number> = {
  '1h': 60 * 60 * 1000,
  '4h': 4 * 60 * 60 * 1000,
  '1d': 24 * 60 * 60 * 1000,
  '1w': 7 * 24 * 60 * 60 * 1000,
};

/**
 * Buckets per-trade samples into OHLC candles. Each sample is
 * { occurredAt, unitPrice, quantity }. Bucket size determined by interval;
 * empty intervals are omitted (the chart fills its own gaps).
 */
export function bucketSamples(
  samples: { occurred_at: Date; unit_price: string; quantity: number }[],
  interval: CandleInterval,
): Candle[] {
  const step = INTERVAL_MS[interval];
  const buckets = new Map<number, Candle>();
  for (const s of samples) {
    const t = s.occurred_at.getTime();
    const start = Math.floor(t / step) * step;
    const price = parseFloat(s.unit_price);
    if (!Number.isFinite(price)) continue;
    const existing = buckets.get(start);
    if (!existing) {
      buckets.set(start, {
        bucketStart: new Date(start),
        open: price,
        high: price,
        low: price,
        close: price,
        volume: s.quantity,
      });
    } else {
      existing.close = price;
      if (price > existing.high) existing.high = price;
      if (price < existing.low) existing.low = price;
      existing.volume += s.quantity;
    }
  }
  return Array.from(buckets.values()).sort((a, b) => a.bucketStart.getTime() - b.bucketStart.getTime());
}
