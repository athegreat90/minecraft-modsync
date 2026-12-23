import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';

/**
 * 300 files in an inventory order that is not name order. Everything follows from the number `k` in the name:
 * `k % 4` gives Modrinth, CurseForge, unknown, user-created; `k % 5` gives server only, client required,
 * unreviewed, provider unavailable, waiting for classification.
 */
const ENTRIES = Array.from({ length: 300 }, (_, i) => {
  const k = (i * 7) % 300;
  return {
    fileName: `mod-${String(k).padStart(3, '0')}.jar`,
    sha512: `sha-${k}`,
    shortHash: `h${k}`,
    modIds: [],
    modVersion: '1.0.0',
    classification: ['SERVER_ONLY', 'CLIENT_REQUIRED', null, null, null][k % 5],
    reviewState: ['APPROVED', 'APPROVED', 'NEEDS_REVIEW', 'PENDING_PROVIDER', 'AWAITING_EVALUATION'][k % 5],
    provider: ['MODRINTH', 'CURSEFORGE', null, null][k % 4],
    projectUrl: null,
    autoResolved: false,
    userCreated: k % 4 === 3 ? { registrationId: k, global: false, status: 'EXCLUDED' } : null,
  };
});

const names = (...numbers: number[]) => numbers.map((k) => `mod-${String(k).padStart(3, '0')}.jar`);
const series = (from: number, step: number, count: number) => Array.from({ length: count }, (_, i) => from + i * step);

interface Traffic {
  /** Every request to the API that is not a read. */
  readonly writes: { method: string; path: string; body: unknown }[];
}

/** Serves the 300 files, or the given ones, for `s1` and, under another name, for `s2`. */
async function open(page: Page, search = '', entries: readonly object[] = ENTRIES): Promise<Traffic> {
  const traffic: Traffic = { writes: [] };
  page.on('request', (request) => {
    const { pathname } = new URL(request.url());
    if (pathname.startsWith('/ui/api/') && request.method() !== 'GET') {
      traffic.writes.push({ method: request.method(), path: pathname, body: request.postDataJSON() });
    }
  });
  for (const [id, name] of [['s1', 'Survival'], ['s2', 'Creative']]) {
    await page.route(`**/ui/api/servers/${id}`, async (route) => {
      const response = await route.fetch({ url: route.request().url().replace(/s2$/, 's1') });
      const fixture = await response.json();
      await route.fulfill({ response, json: { ...fixture, info: { ...fixture.info, id, name }, entries, unreviewed: 60, pending: 120 } });
    });
  }
  await page.route('**/ui/api/servers/s1/classification', (route) => route.fulfill({ status: 204 }));
  await page.goto(`/ui/servers/s1${search}`);
  await expect(page.getByRole('heading', { name: 'Survival', level: 1 })).toBeVisible();
  return traffic;
}

const files = (page: Page) => page.locator('#mods-table tbody td[data-label="File"]');
const filter = (page: Page) => page.getByLabel('Filter mods by file name');
const review = (page: Page) => page.getByLabel('Needs review', { exact: true });
const provider = (page: Page) => page.getByLabel('Provider', { exact: true });
const status = (page: Page) => page.getByLabel('Status', { exact: true });
const sortBy = (page: Page) => page.getByLabel('Sort by', { exact: true });
const direction = (page: Page) => page.getByLabel('Direction', { exact: true });
const next = (page: Page) => page.getByRole('navigation', { name: 'Pages' }).getByRole('button', { name: 'Next' });
const query = (page: Page) => Object.fromEntries(new URL(page.url()).searchParams);
const historyLength = (page: Page) => page.evaluate(() => history.length);

test('sort and filters work across pages and survive reload, back and forward without writing', async ({ page }) => {
  const traffic = await open(page);
  await expect(files(page)).toHaveText(names(...series(0, 7, 25)));

  await sortBy(page).selectOption('name');
  await direction(page).selectOption('desc');
  await expect(files(page)).toHaveText(names(...series(299, -1, 25)));
  await provider(page).selectOption('modrinth');
  await expect(files(page)).toHaveText(names(...series(296, -4, 25)));
  await next(page).click();
  await expect(files(page)).toHaveText(names(...series(196, -4, 25)));
  const second = { sort: 'name', dir: 'desc', provider: 'modrinth', page: '2' };
  await expect.poll(() => query(page)).toEqual(second);

  await page.reload();
  await expect(files(page)).toHaveText(names(...series(196, -4, 25)));
  await expect(provider(page)).toHaveValue('modrinth');
  await expect(direction(page)).toHaveValue('desc');

  await page.goBack();
  await expect(files(page)).toHaveText(names(...series(296, -4, 25)));
  await page.goBack();
  await expect(files(page)).toHaveText(names(...series(299, -1, 25)));
  await expect(provider(page)).toHaveValue('');
  await page.goForward();
  await page.goForward();
  await expect(files(page)).toHaveText(names(...series(196, -4, 25)));
  await expect.poll(() => query(page)).toEqual(second);

  await page.getByRole('button', { name: 'Reset view' }).click();
  await expect(files(page)).toHaveText(names(...series(0, 7, 25)));
  await expect.poll(() => query(page)).toEqual({});
  await page.goBack();
  await expect(files(page)).toHaveText(names(...series(196, -4, 25)));
  expect(traffic.writes).toEqual([]);
});

test('typing in the filter adds no history entries', async ({ page }) => {
  const traffic = await open(page);
  const before = await historyLength(page);

  await filter(page).pressSequentially('mod-02');

  await expect(files(page)).toHaveCount(10);
  await expect.poll(() => query(page)).toEqual({ q: 'mod-02' });
  expect(await historyLength(page)).toBe(before);
  await expect(filter(page)).toBeFocused();
  expect(traffic.writes).toEqual([]);
});

test('a direct link applies every filter', async ({ page }) => {
  await open(page, '?q=mod-1&review=1&provider=modrinth&status=unreviewed&sort=name&dir=desc');

  await expect(files(page)).toHaveText(names(192, 172, 152, 132, 112));
  await expect(page.locator('#mods-count')).toHaveText('Showing 5 of 300 mods');
  await expect(filter(page)).toHaveValue('mod-1');
  await expect(review(page)).toBeChecked();
  await expect(status(page)).toHaveValue('unreviewed');
});

test('another server starts clean and back returns to the filtered view', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  const traffic = await open(page, '?provider=curseforge&sort=name');
  await expect(files(page)).toHaveText(names(...series(1, 4, 25)));

  await page.getByRole('link', { name: 'Servers', exact: true }).click();
  await page.locator('a[href="/ui/servers/s2"]').click();
  await expect(page.getByRole('heading', { name: 'Creative', level: 1 })).toBeVisible();
  await expect(files(page)).toHaveText(names(...series(0, 7, 25)));
  await expect(provider(page)).toHaveValue('');
  expect(query(page)).toEqual({});

  await page.goBack();
  await page.goBack();
  await expect(page.getByRole('heading', { name: 'Survival', level: 1 })).toBeVisible();
  await expect(files(page)).toHaveText(names(...series(1, 4, 25)));
  await expect(provider(page)).toHaveValue('curseforge');
  expect(traffic.writes).toEqual([]);
});

test('375px: Classify with the extra help keeps the last row and Reason in view together', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 812 });
  // Mod ids on a file no provider knows add "Mark as mine" to the row and to the help above the form.
  const entries = ENTRIES.map((e) => (e.provider === null && !e.userCreated ? { ...e, modIds: [e.fileName.replace('.jar', '')] } : e));
  const traffic = await open(page, '?provider=unknown&status=unreviewed&sort=name', entries);
  await expect(files(page)).toHaveText(names(...series(2, 20, 15)));
  const row = page.locator('#mods-table tbody tr').filter({ has: page.locator('button[data-sha="sha-282"]') });
  const classify = row.getByRole('button', { name: 'Classify' });
  await expect(classify).not.toBeInViewport();

  await classify.click();

  const reason = page.getByLabel('Reason');
  const classification = page.getByLabel('Classification', { exact: true });
  await expect(classification).toBeFocused();
  const form = page.locator('#classify-form');
  await expect(form.getByText('Classifying alone does not publish a file no provider knows.')).toBeVisible();
  await expect(form.getByText('Mark as mine')).toBeVisible();
  await expect(form.getByRole('button', { name: 'Find project' })).toBeVisible();
  // The page may scroll smoothly: judge where it comes to rest, not a frame on the way there.
  await page.evaluate(
    () =>
      new Promise<void>((resolve) => {
        let last = window.scrollY;
        let still = 0;
        const frame = () => {
          still = window.scrollY === last ? still + 1 : 0;
          last = window.scrollY;
          if (still < 10) {
            requestAnimationFrame(frame);
          } else {
            resolve();
          }
        };
        requestAnimationFrame(frame);
      }),
  );
  await expect(row.getByText('mod-282.jar', { exact: true })).toBeInViewport({ ratio: 1 });
  await expect(classify).toBeInViewport({ ratio: 1 });
  await expect(reason).toBeInViewport({ ratio: 1 });
  await expect(classification).toBeInViewport({ ratio: 1 });
  await expect(classification).toBeFocused();
  expect(traffic.writes).toEqual([]);
});

for (const viewport of [{ width: 320, height: 812 }, { width: 1440, height: 900 }]) {
  test(`${viewport.width}px: Classify opens at the row and sends the same request`, async ({ page }) => {
    await page.setViewportSize(viewport);
    const traffic = await open(page, '?provider=modrinth&sort=name&page=2');
    const row = page.locator('#mods-table tbody tr').filter({ has: page.locator('button[data-sha="sha-148"]') });

    await row.getByRole('button', { name: 'Classify' }).click();

    const reason = page.getByLabel('Reason');
    await expect(page.getByLabel('Classification', { exact: true })).toBeFocused();
    await expect(reason).toBeInViewport();
    await expect(row).toBeInViewport();
    await expect(row.locator('xpath=following-sibling::tr[1]').locator('#classify-form')).toBeVisible();
    if (viewport.width >= 768) {
      const table = await page.locator('#mods-table').boundingBox();
      const cell = await page.locator('#classify-form').locator('xpath=..').boundingBox();
      expect(cell?.width, 'the form cell spans the table').toBeCloseTo(table?.width ?? 0, 0);
    }
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
    expect(overflow, 'horizontal overflow in px').toBeLessThanOrEqual(0);
    const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa', 'wcag22aa']).analyze();
    expect(axe.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join(' | ')}`)).toEqual([]);

    await reason.fill('checked');
    await page.getByRole('button', { name: 'Approve' }).click();

    await expect(page.getByText('Classification saved.')).toBeVisible();
    await expect(row.getByRole('button', { name: 'Classify' })).toBeFocused();
    await expect(row).toBeInViewport();
    await expect(files(page)).toHaveText(names(...series(100, 4, 25)));
    expect(query(page)).toEqual({ provider: 'modrinth', sort: 'name', page: '2' });
    expect(traffic.writes).toEqual([
      { method: 'PUT', path: '/ui/api/servers/s1/classification', body: { sha512: 'sha-148', classification: 'CLIENT_REQUIRED', reason: 'checked' } },
    ]);
  });
}
