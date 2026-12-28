/** What every developer app, connect and key action answers with. */
export interface AppActionResult {
  ok: boolean;
  error?: string;
  /** Set when the change was made but its audit row could not be written. */
  note?: string;
  /** A new token or signing secret, shown once. */
  token?: string;
  appId?: string;
  keyId?: number;
  verified?: boolean;
}
