import { test, expect } from '@playwright/test';

// A third-party asset that stalls mid-response holds back the `load` event, so
// every page.goto that renders it times out (PAR-607). The managed browser must
// refuse such hosts itself (see playwright.config.ts), however healthy they are.
test.skip(!process.env.E2E_LINKED_STORAGE, 'only the managed e2e browser is isolated');

for (const url of [
  'https://www.democracycraft.net/data/assets/logo_alternate/dc-emblem.png',
  'https://www.mcstatecraft.com/data/assets/logo_alternate/sc-emblem.png',
  'https://www.mcbusinesscraft.com/data/bc/bc-logo.png',
  'https://static.minecraftitemids.com/64/diamond.png',
]) {
  test(`the browser cannot reach ${new URL(url).hostname}`, async ({ page }) => {
    await expect(page.goto(url)).rejects.toThrow('net::ERR_NAME_NOT_RESOLVED');
  });
}
