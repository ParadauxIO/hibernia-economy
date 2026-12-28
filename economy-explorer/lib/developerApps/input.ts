import { z } from 'zod';
import { APP_PERMISSIONS } from '@/lib/developerApps/permissions';
import { parseMoney } from '@/lib/money';

// Checks on what a browser posts. REST checks the same rules again.

const required = (max: number, label: string) =>
  z.string().trim().min(1, `${label} is required.`).max(max, `${label} can be at most ${max} characters.`);

const webUrl = (label: string) => z.union([z.string(), z.null()]).optional()
  .transform((v) => v?.trim() || null)
  .refine((v) => v === null || (v.length <= 2048 && isWebUrl(v)), `${label} must be a web address starting with https:// or http://.`);

export function isWebUrl(value: string): boolean {
  try {
    const url = new URL(value);
    return (url.protocol === 'https:' || url.protocol === 'http:') && !url.username && !url.password;
  } catch {
    return false;
  }
}

export const versionSchema = z.object({
  name: required(64, 'Name'),
  description: required(1000, 'Description'),
  permissions: z.array(z.enum(APP_PERMISSIONS)).min(1, 'Choose at least one permission.')
    .transform((p) => APP_PERMISSIONS.filter((known) => p.includes(known))),
  permissionReason: required(1000, 'The reason for these permissions'),
  returnUrl: webUrl('Return URL'),
  websiteUrl: webUrl('Website'),
  discordUrl: webUrl('Discord invite'),
  sourceUrl: webUrl('Source code'),
  supportContact: required(255, 'Support contact'),
  discordHandle: required(64, 'Discord username'),
  backupContact: required(255, 'Backup contact'),
  hostingProvider: required(128, 'Hosting provider'),
});

/** A positive money amount with at most two decimals, or null. */
export function amount(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const text = value.trim();
  if (!/^\d{1,15}(\.\d{1,2})?$/.test(text)) return null;
  return parseMoney(text) > 0n ? text : null;
}

export const AMOUNT_ERROR = 'Enter both limits as amounts above zero, with at most two decimals.';

export const HOSTNAME = /^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9-]{2,63}$/;
