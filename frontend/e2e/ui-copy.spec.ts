import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

// Labels, plurals, error states and setup guidance on the built SPA, plus the usage guide they point to.

const SERVER_API = '**/ui/api/servers/s1';
const RAW_ENUM = /\b(MANUAL|TRUSTED_AUTO|REVIEW_UNKNOWN|CLIENT|ADMIN)\b/;
const REPOSITORY_FILE = /^https:\/\/github\.com\/athegreat90\/minecraft-modsync\/blob\/main\/([^#]+)#(.+)$/;

/** Text of a file of this repository, by its path from the root. */
function repositoryFile(path: string): string {
  return readFileSync(join(test.info().project.testDir, '..', '..', path), 'utf8');
}

/** The anchors GitHub gives the headings of a Markdown file. */
function anchors(markdown: string): string[] {
  return Array.from(markdown.matchAll(/^#{1,6} +(.+)$/gm), ([, title]) => title.trim().toLowerCase().replace(/[^\p{L}\p{N} _-]/gu, '').replace(/ /g, '-'));
}

/** Changes what the mock server answers for one read. */
async function patch(page: Page, url: string, change: (body: any) => unknown): Promise<void> {
  await page.route(url, async (route) => {
    const response = await route.fetch();
    await route.fulfill({ response, json: change(await response.json()) });
  });
}

test('the dashboard shows every publication policy as a label', async ({ page }) => {
  await patch(page, '**/ui/api/overview', (rows) => rows.map((row: object, i: number) => ({ ...row, policy: ['TRUSTED_AUTO', 'MANUAL', 'REVIEW_UNKNOWN'][i % 3] })));

  await page.goto('/ui/');

  const servers = page.getByRole('list', { name: 'Servers' });
  for (const label of ['Trusted auto', 'Manual', 'Review unknown']) {
    await expect(servers.getByText(label, { exact: true }).first()).toBeVisible();
  }
  expect(await page.getByRole('main').textContent()).not.toMatch(RAW_ENUM);
});

test('the user list and an account show roles as labels', async ({ page }) => {
  await page.goto('/ui/users');

  await expect(page.locator('td[data-label="Role"]')).toHaveText(['Client', 'Client', 'Admin']);
  expect(await page.getByRole('main').textContent()).not.toMatch(RAW_ENUM);

  await page.goto('/ui/users/u1');
  await expect(page.getByRole('main').getByText('Client', { exact: true })).toBeVisible();
  expect(await page.getByRole('main').textContent()).not.toMatch(RAW_ENUM);
});

for (const [count, noun] of [[0, 'mods'], [1, 'mod'], [2, 'mods']] as const) {
  test(`the dashboard counts ${count} user-created ${noun}`, async ({ page }) => {
    await patch(page, '**/ui/api/user-created-mods/summary', () => ({ total: count, enabled: count }));

    await page.goto('/ui/');

    await expect(page.getByRole('link', { name: `${count} user-created ${noun} registered`, exact: true })).toBeVisible();
  });
}

for (const [count, noun] of [[1, 'device'], [2, 'devices']] as const) {
  test(`an account counts ${count} active ${noun}`, async ({ page }) => {
    await patch(page, '**/ui/api/users/u1', (detail) => ({ ...detail, activeDevices: count }));

    await page.goto('/ui/users/u1');

    await expect(page.getByText(`${count} active ${noun}`, { exact: true })).toBeVisible();
  });
}

for (const status of [404, 409, 502, 503]) {
  test(`a ${status} on the server page is explained, and Retry reads it again without reloading`, async ({ page }) => {
    let failing = true;
    let reads = 0;
    await page.route(SERVER_API, (route) => {
      reads++;
      return failing ? route.fulfill({ status, body: '' }) : route.fallback();
    });
    await page.goto('/ui/servers/s1');

    await expect(page.getByRole('heading', { level: 1 })).toContainText(/server/i);
    const alert = page.getByRole('main').getByRole('alert');
    await expect(alert).toContainText(/server/i);
    await expect(alert).toContainText(/retry|try again|server list/i);

    // A full reload would drop this mark.
    await page.evaluate(() => document.body.setAttribute('data-same-document', ''));
    failing = false;
    await page.getByRole('button', { name: 'Retry' }).click();

    await expect(page.getByRole('heading', { name: 'Survival', level: 1 })).toBeVisible();
    await expect(alert).toHaveCount(0);
    await expect(page.locator('body[data-same-document]')).toHaveCount(1);
    expect(reads).toBe(2);
  });
}

for (const [code, status, message, action] of [
  ['PROVIDER_NOT_FOUND', 502, 'Unknown provider project', /check|choose|classify|remove|verify/i],
  ['PROVIDER_RATE_LIMITED', 429, 'Provider rate limit reached', /wait/i],
  ['PROVIDER_TIMEOUT', 504, 'The provider did not answer in time', /try again|retry/i],
  ['PROVIDER_UNAVAILABLE', 503, 'The provider is temporarily unavailable', /try again|retry/i],
] as const) {
  test(`Find project explains ${code} on the file's own row`, async ({ page }) => {
    await patch(page, SERVER_API, (server) => ({ ...server, entries: [{ ...server.entries[3], fileName: 'mystery.jar', userCreated: null, provider: null }] }));
    await page.route(`${SERVER_API}/entries/*/suggestions`, (route) => route.fulfill({ status, json: { code, message, correlationId: 'fixture' } }));
    await page.goto('/ui/servers/s1');
    await page.getByRole('button', { name: 'Classify' }).click();

    await page.getByRole('button', { name: 'Find project' }).click();

    // The form's reason field has its own alert; this one is the provider search's.
    const alert = page.locator('#classify-form ms-suggestions').getByRole('alert');
    await expect(alert).toContainText('mystery.jar');
    await expect(alert).toContainText(/provider/i);
    await expect(alert).toContainText(action);
    await expect(alert).not.toContainText(code);
  });
}

test('a server without an inventory links to a setup step that exists, until the inventory arrives', async ({ page }) => {
  let inventoryAt: string | null = null;
  await patch(page, SERVER_API, (server) => ({ ...server, info: { ...server.info, inventoryAt }, entries: inventoryAt ? server.entries : [], unreviewed: 0 }));
  await page.goto('/ui/servers/s1');

  const main = page.getByRole('main');
  await expect(main.getByText(/scanner agent/i)).toBeVisible();
  const guide = main.locator('a[href^="https://github.com/athegreat90/minecraft-modsync/blob/main/"]');
  await expect(guide).toBeVisible();
  const [, path, anchor] = REPOSITORY_FILE.exec((await guide.getAttribute('href')) ?? '') ?? [];
  expect(['docs/USAGE.md', 'docker/agent/README.md']).toContain(path);
  expect(anchors(repositoryFile(path))).toContain(anchor);

  inventoryAt = '2026-11-14T10:00:00Z';
  await page.reload();

  await expect(page.locator('#mods-table')).toBeVisible();
  await expect(main.getByText(/scanner agent/i)).toHaveCount(0);
  await expect(guide).toHaveCount(0);
});

test('the usage guide describes the web interface', () => {
  const guide = repositoryFile('docs/USAGE.md');
  const introduction = guide.slice(guide.indexOf('## 0.'), guide.indexOf('## 1.'));

  expect(guide).not.toMatch(/no\*{0,2} admin web UI/i);
  expect(introduction).toMatch(/web (UI|interface)|dashboard/i);
  expect(introduction).toContain('/ui');
});
