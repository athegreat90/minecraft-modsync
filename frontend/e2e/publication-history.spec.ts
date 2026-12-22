import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Locator, type Page } from '@playwright/test';

const VIEWPORTS = [
  { width: 320, height: 812 },
  { width: 375, height: 812 },
  { width: 768, height: 1024 },
  { width: 1440, height: 900 },
];
const DESKTOP = { width: 1440, height: 900 };
const FILE_COUNTS = [1, 6, 30, 300];
const OUTCOMES = ['REVIEW_REQUIRED', 'PUBLISHED', 'TEMPORARILY_UNAVAILABLE'];
const PATH = '/ui/servers/s1';

interface Scenario {
  readonly files: number;
  readonly attempts: number;
  readonly extra?: Record<string, unknown>;
  readonly newestOutcome?: string;
  /** Query string of the opened address, with its `?`. */
  readonly search?: string;
}

interface Traffic {
  readonly writes: string[];
  readonly pageLoads: string[];
}

/** File names as the server joins them; the first has no point where a browser would break it. */
function detailOf(files: number, attempt: number): string {
  const names = Array.from({ length: files }, (_, i) => (i === 0 ? `${'unbroken'.repeat(30)}${attempt}.jar` : `mod-${i}-for-attempt-${attempt}.jar`));
  return `Needs review: ${names.join(', ')}`;
}

/** Serves the existing `s1` fixture with the wanted number of files and attempts, and records what the page requests. */
async function open(page: Page, { files, attempts, extra = {}, newestOutcome, search = '' }: Scenario): Promise<Traffic> {
  const traffic: Traffic = { writes: [], pageLoads: [] };
  page.on('request', (request) => {
    const { pathname } = new URL(request.url());
    if (pathname.startsWith('/ui/api/') && request.method() !== 'GET') {
      traffic.writes.push(`${request.method()} ${pathname}`);
    }
    if (pathname === '/ui/api/servers/s1') {
      traffic.pageLoads.push(pathname);
    }
  });
  await page.route('**/ui/api/servers/s1', async (route) => {
    const response = await route.fetch();
    const fixture = await response.json();
    const entries = Array.from({ length: files }, (_, i) => ({
      ...fixture.entries[i % fixture.entries.length],
      fileName: `inventory-${i}.jar`,
      sha512: `inventory-sha-${i}`,
      classification: null,
      userCreated: null,
    }));
    const history = Array.from({ length: attempts }, (_, i) => ({
      id: attempts - i,
      scanId: `scan-${attempts - i}`,
      policy: 'TRUSTED_AUTO',
      outcome: i === 0 && newestOutcome ? newestOutcome : OUTCOMES[i % OUTCOMES.length],
      revision: fixture.manifestRevision,
      detail: detailOf(files, i),
      actor: 'system',
      createdAt: new Date(Date.UTC(2026, 10, 14, 10) - i * 3_600_000).toISOString(),
    }));
    await route.fulfill({ response, json: { ...fixture, entries, unreviewed: files, pending: 0, history, ...extra } });
  });
  await page.goto(PATH + search);
  await expect(page.getByRole('heading', { name: 'Survival', level: 1 })).toBeVisible();
  await page.evaluate(() => document.fonts.ready);
  return traffic;
}

function disclosure(page: Page): Locator {
  return page.getByRole('button', { name: /^Publication history/ });
}

/** Summary buttons of the attempts on the current history page. */
function rows(page: Page): Locator {
  return page.getByRole('list', { name: 'Publication attempts' }).locator('> li').locator('button[aria-expanded]');
}

async function panelOf(page: Page, row: Locator): Promise<Locator> {
  const id = await row.getAttribute('aria-controls');
  expect(id).toBeTruthy();
  return page.locator(`[id="${id}"]`);
}

async function expectNoOverflow(page: Page): Promise<void> {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(overflow, 'horizontal overflow in px').toBeLessThanOrEqual(0);
}

/** How the element that holds exactly `detail` is laid out, or `null` when no element does. */
function layoutOfExactText(panel: Locator, detail: string): Promise<{ hiddenX: number; hiddenY: number } | null> {
  return panel.evaluate((element, wanted) => {
    const holder = Array.from(element.querySelectorAll('*')).find((e) => e.textContent === wanted);
    return holder ? { hiddenX: holder.scrollWidth - holder.clientWidth, hiddenY: holder.scrollHeight - holder.clientHeight } : null;
  }, detail);
}

/** Distance of the first mod from the top of the document. */
async function firstModY(page: Page): Promise<number> {
  const mod = page.getByRole('region', { name: 'Server mods' }).getByText('inventory-0.jar', { exact: true });
  await expect(mod).toBeVisible();
  return mod.evaluate((element) => element.getBoundingClientRect().top + window.scrollY);
}

for (const viewport of VIEWPORTS) {
  for (const files of FILE_COUNTS) {
    test(`${viewport.width}x${viewport.height}, ${files} files: compact history with the full detail by keyboard`, async ({ page }) => {
      await page.setViewportSize(viewport);
      const traffic = await open(page, { files, attempts: 100 });

      await expect(page.getByRole('link', { name: 'Jump to mods' })).toBeInViewport({ ratio: 1 });
      await expect(disclosure(page)).toHaveAttribute('aria-expanded', 'false');
      await expect(rows(page)).toHaveCount(0);
      await expectNoOverflow(page);

      await disclosure(page).focus();
      await page.keyboard.press('Enter');
      await expect(rows(page)).toHaveCount(5);
      for (const row of await page.getByRole('list', { name: 'Publication attempts' }).locator('> li').all()) {
        const lines = await row.evaluate((element) => {
          const summary = element.querySelector('button[aria-expanded]') ?? element;
          return element.getBoundingClientRect().height / Number.parseFloat(getComputedStyle(summary).lineHeight);
        });
        expect(lines, 'row height in text lines').toBeLessThanOrEqual(3);
      }

      const row = rows(page).first();
      await row.focus();
      await page.keyboard.press('Enter');
      await expect(row).toHaveAttribute('aria-expanded', 'true');
      const panel = await panelOf(page, row);
      await expect(panel).toBeVisible();
      const layout = await layoutOfExactText(panel, detailOf(files, 0));
      expect(layout, 'an element with the exact detail').not.toBeNull();
      expect(layout!.hiddenX).toBeLessThanOrEqual(1);
      expect(layout!.hiddenY).toBeLessThanOrEqual(1);
      await expectNoOverflow(page);

      const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa', 'wcag22aa']).analyze();
      expect(axe.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join(' | ')}`)).toEqual([]);

      await panel.getByRole('button', { name: 'Close details' }).focus();
      await page.keyboard.press('Enter');
      await expect(row).toHaveAttribute('aria-expanded', 'false');
      await expect(row).toBeFocused();

      await disclosure(page).focus();
      await page.keyboard.press('Enter');
      await expect(disclosure(page)).toHaveAttribute('aria-expanded', 'false');
      await expect(rows(page)).toHaveCount(0);
      await expect(disclosure(page)).toBeFocused();
      expect(traffic.writes).toEqual([]);
    });
  }

  test(`${viewport.width}x${viewport.height}: the first mod stays put however long the history is`, async ({ page, context }) => {
    await page.setViewportSize(viewport);
    await open(page, { files: 30, attempts: 1 });
    const short = await firstModY(page);

    const other = await context.newPage();
    await other.setViewportSize(viewport);
    await open(other, { files: 30, attempts: 100 });
    expect(Math.abs((await firstModY(other)) - short)).toBeLessThanOrEqual(1);

    await disclosure(other).click();
    await expect(rows(other)).toHaveCount(5);
    expect(Math.abs((await firstModY(other)) - short)).toBeLessThanOrEqual(1);
  });

  test(`${viewport.width}x${viewport.height}: the top links move focus without a reload`, async ({ page }) => {
    await page.setViewportSize(viewport);
    const traffic = await open(page, { files: 300, attempts: 100, search: '?from=test' });
    await page.evaluate(() => ((window as unknown as { __kept: boolean }).__kept = true));

    await page.getByRole('link', { name: 'Jump to mods' }).focus();
    await page.keyboard.press('Enter');
    const heading = page.getByRole('heading', { name: 'Server mods' });
    await expect(heading).toBeFocused();
    await expect(heading).toBeInViewport();
    await expect(page).toHaveURL(/\/ui\/servers\/s1\?from=test#mods$/);

    await page.getByRole('link', { name: 'Jump to publication history' }).click();
    await expect(disclosure(page)).toBeFocused();
    await expect(disclosure(page)).toBeInViewport();

    await expect(page).toHaveURL(/\/ui\/servers\/s1\?from=test#publication-history$/);
    expect(await page.evaluate(() => (window as unknown as { __kept?: boolean }).__kept)).toBe(true);
    expect(traffic.pageLoads).toHaveLength(1);
    expect(traffic.writes).toEqual([]);
  });
}

test('provider problems, status and actions are above the fold on a desktop', async ({ page }) => {
  await page.setViewportSize(DESKTOP);
  await open(page, { files: 300, attempts: 100, newestOutcome: 'TEMPORARILY_UNAVAILABLE', extra: { curseForgeStatus: 'UNAVAILABLE' } });

  await expect(page.getByText('CurseForge is unavailable right now.')).toBeInViewport({ ratio: 1 });
  await expect(page.getByText('Temporary failure')).toBeInViewport({ ratio: 1 });
  await expect(page.getByText(/Minecraft 1\.21\.1/)).toBeInViewport({ ratio: 1 });
  await expect(page.getByRole('link', { name: 'Mod updates' })).toBeInViewport({ ratio: 1 });
});

test('long metadata wraps on a narrow phone and missing metadata leaves no blank label', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 812 });
  const revision = String(Number.MAX_SAFE_INTEGER);
  const scanId = `scan-${'0123456789abcdef'.repeat(12)}`;
  const attempt = { outcome: 'PUBLISHED', detail: 'Published', actor: 'system', createdAt: '2026-11-14T10:00:00Z' };
  const history = [
    { ...attempt, id: 2, revision: Number.MAX_SAFE_INTEGER, scanId, policy: 'TRUSTED_AUTO' },
    { ...attempt, id: 1, revision: null },
  ];
  await open(page, { files: 1, attempts: 0, extra: { history } });
  await disclosure(page).click();

  const full = rows(page).first();
  await full.click();
  await expect(full).toHaveAttribute('aria-expanded', 'true');
  const fullPanel = await panelOf(page, full);
  for (const value of [revision, scanId]) {
    await expect(fullPanel.getByText(value, { exact: true })).toBeVisible();
    const layout = await layoutOfExactText(fullPanel, value);
    expect(layout, `an element with exactly ${value}`).not.toBeNull();
    expect(layout!.hiddenX).toBeLessThanOrEqual(1);
  }
  await expect(fullPanel.getByText('Policy', { exact: true })).toBeVisible();
  await expectNoOverflow(page);

  const partial = rows(page).last();
  await partial.click();
  await expect(partial).toHaveAttribute('aria-expanded', 'true');
  const partialPanel = await panelOf(page, partial);
  await expect(partialPanel.getByText('Actor', { exact: true })).toBeVisible();
  await expect(partialPanel.getByText('Scan', { exact: true })).toHaveCount(0);
  await expect(partialPanel.getByText('Policy', { exact: true })).toHaveCount(0);
});

test('Older reaches the last of 100 attempts, five at a time, and a reload starts over', async ({ page }) => {
  await page.setViewportSize(DESKTOP);
  const traffic = await open(page, { files: 6, attempts: 100 });
  await disclosure(page).click();
  const older = page.getByRole('button', { name: 'Older', exact: true });
  const newer = page.getByRole('button', { name: 'Newer', exact: true });
  await expect(newer).toBeDisabled();

  const seen: string[] = [];
  for (let index = 0; index < 20; index++) {
    await expect(rows(page)).toHaveCount(5);
    seen.push(...(await rows(page).allInnerTexts()));
    if (index < 19) {
      await older.click();
      await expect(rows(page).first()).not.toHaveText(seen[index * 5], { useInnerText: true });
    }
  }
  expect(new Set(seen).size).toBe(100);
  await expect(older).toBeDisabled();
  await expect(newer).toBeEnabled();

  const oldest = rows(page).last();
  await oldest.click();
  await expect(oldest).toHaveAttribute('aria-expanded', 'true');
  expect(await layoutOfExactText(await panelOf(page, oldest), detailOf(6, 99))).not.toBeNull();
  expect(traffic.writes).toEqual([]);

  await page.reload();
  await expect(disclosure(page)).toHaveAttribute('aria-expanded', 'false');
  await expect(rows(page)).toHaveCount(0);
});
