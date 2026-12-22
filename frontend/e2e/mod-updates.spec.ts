import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';

const PLANS = '**/ui/api/servers/s1/mod-updates/plans';
const JOBS = '**/ui/api/servers/s1/mod-updates/jobs';
const PLAN = { plan: { id: 'p1', operations: [{ fileName: 'create-6.0.6.jar', replaces: 'create-6.0.4.jar', size: 1 }] } };
const IDLE_JOBS = { allowed: true, agentCanUpdate: true, jobs: [] };

const VIEW = '**/ui/api/servers/s1/mod-updates';

/** Wire statuses with how often each appears; every card gets a different total so a swapped card shows. */
const FIXTURE_COUNTS: Record<string, number> = {
  UPDATE_AVAILABLE: 1,
  UP_TO_DATE: 2,
  MANUAL_DOWNLOAD_REQUIRED: 1,
  MANUAL_REVIEW_REQUIRED: 1,
  DEPENDENCY_CONFLICT: 1,
  USER_CREATED_EXCLUDED: 4,
  PROVIDER_UNAVAILABLE: 1,
  PROVIDER_UNAUTHORIZED: 1,
  PROVIDER_RATE_LIMITED: 1,
  ERROR: 2,
  NO_COMPATIBLE_VERSION: 2,
  PROVIDER_NOT_FOUND: 2,
  PROVIDER_DISABLED: 2,
  DOWNGRADE_BLOCKED: 3,
  STALE_INVENTORY: 2,
  AGENT_UNSUPPORTED: 2,
  FUTURE_STATUS: 5,
  ANOTHER_FUTURE_STATUS: 3,
};
const SUMMARY_VIEW = {
  serverId: 's1',
  minecraftVersion: '1.21.1',
  loader: 'neoforge',
  loaderVersion: null,
  checking: false,
  checkedAt: '2026-01-03T10:00:00Z',
  stale: false,
  failed: false,
  entries: Object.entries(FIXTURE_COUNTS).flatMap(([status, count]) =>
    Array.from({ length: count }, (_, i) => ({ fileName: `${status.toLowerCase()}-${i}.jar`, sha512: `${status}-${i}`, name: `${status.toLowerCase()}-${i}`, status })),
  ),
};
const SUMMARY_TOTALS = {
  Installed: 36,
  Updates: 1,
  'Up to date': 2,
  'Needs you': 3,
  Yours: 4,
  'Could not check': 5,
  'Not available': 6,
  Blocked: 7,
  Other: 8,
};
const VIEWPORTS = [
  { name: 'mobile', width: 375, height: 740 },
  { name: 'desktop', width: 1280, height: 900 },
] as const;

/** Collects font requests and anything a real user would never see go wrong. */
function watch(page: Page): { problems: string[]; external: string[] } {
  const problems: string[] = [];
  const external: string[] = [];
  page.on('console', (message) => message.type() === 'error' && problems.push(`console: ${message.text()}`));
  page.on('pageerror', (error) => problems.push(`pageerror: ${error.message}`));
  page.on('request', (request) => !request.url().startsWith('http://localhost') && external.push(request.url()));
  return { problems, external };
}

/** Lets the updates page write, answers the plan, and holds the approval POST until `release()`. */
async function stage(page: Page, approval: { status: number; body: string } = { status: 200, body: '{}' }) {
  let release: () => void = () => undefined;
  const gate = new Promise<void>((resolve) => (release = resolve));
  const seen = { previews: 0, approvals: 0, key: '' };
  await page.route(PLANS, (route) => {
    seen.previews++;
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(PLAN) });
  });
  await page.route(JOBS, async (route) => {
    if (route.request().method() === 'GET') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(IDLE_JOBS) });
    }
    seen.approvals++;
    seen.key = (route.request().postDataJSON() as { idempotencyKey: string }).idempotencyKey;
    await gate;
    return route.fulfill({ status: approval.status, contentType: 'application/json', body: approval.body });
  });
  return { seen, release };
}

async function openPreview(page: Page): Promise<void> {
  await page.goto('/ui/servers/s1/updates');
  await page.getByRole('button', { name: /Select all stable updates/ }).click();
  await page.getByRole('button', { name: /^Preview 1 update$/ }).click();
  await expect(page.getByRole('button', { name: 'Approve and apply' })).toBeEnabled();
}

for (const theme of ['dark', 'amoled'] as const) {
  test.describe(`mod updates, ${theme}`, () => {
    test.beforeEach(async ({ page }) => {
      await page.addInitScript((id) => localStorage.setItem('modsync.theme', id), theme);
    });

    test('preview then approve: one request for rapid clicks, stable size, then the page recovers', async ({ page }) => {
      const { problems, external } = watch(page);
      const { seen, release } = await stage(page);
      await openPreview(page);
      const approve = page.getByRole('button', { name: /Approve and apply|Approving…/ });
      const before = await approve.boundingBox();

      await approve.evaluate((element: HTMLButtonElement) => {
        element.click();
        element.click();
        element.click();
      });

      await expect(approve).toHaveAttribute('aria-busy', 'true');
      await expect(approve).toContainText('Approving…');
      const during = await approve.boundingBox();
      expect(during?.width).toBeCloseTo(before?.width ?? 0, 0);
      expect(during?.height).toBeCloseTo(before?.height ?? 0, 0);
      // Unrelated actions stay usable while the approval runs.
      await expect(page.getByRole('button', { name: 'Check for updates' })).toBeEnabled();
      expect((await new AxeBuilder({ page }).analyze()).violations.map((v) => v.id)).toEqual([]);

      release();
      await expect(page.getByText(/Update approved/)).toBeVisible();
      await expect(page.locator('#preview')).toHaveCount(0);
      expect(seen.approvals).toBe(1);
      expect(seen.key).toMatch(/^[0-9a-f]{32}$/);
      expect(problems).toEqual([]);
      expect(external).toEqual([]);
    });

    test('a refused approval says why and leaves the preview usable', async ({ page }) => {
      const { problems } = watch(page);
      const { release } = await stage(page, { status: 409, body: JSON.stringify({ code: 'X', message: 'The inventory changed.' }) });
      release();
      await openPreview(page);
      const approve = page.getByRole('button', { name: 'Approve and apply' });

      await approve.click();

      await expect(page.getByText('The inventory changed.')).toBeVisible();
      await expect(approve).toBeEnabled();
      await expect(page.locator('#preview')).toBeVisible();
      expect(problems.filter((p) => !p.includes('409'))).toEqual([]);
    });

    test('a disabled approval says why next to the button', async ({ page }) => {
      await page.route(PLANS, (route) => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(PLAN) }));
      await page.route(JOBS, (route) =>
        route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ allowed: false, agentCanUpdate: false, jobs: [] }) }),
      );
      await page.goto('/ui/servers/s1/updates');
      await page.getByRole('button', { name: /Select all stable updates/ }).click();
      await page.getByRole('button', { name: /^Preview 1 update$/ }).click();

      const approve = page.getByRole('button', { name: 'Approve and apply' });
      const reason = page.locator('#preview #approve-blocked');

      await expect(approve).toBeDisabled();
      await expect(reason).toBeVisible();
      await expect(reason).toContainText('Updates are disabled for this server');
      await expect(reason).toContainText('The assigned agent is read-only');
      await expect(approve).toHaveAttribute('aria-describedby', 'approve-blocked');
      expect((await new AxeBuilder({ page }).analyze()).violations.map((v) => v.id)).toEqual([]);
      await page.screenshot({ path: process.env['SHOT_FILE'] ?? 'test-results/approve-blocked.png', fullPage: true });
    });

    test('an approved update shows its progress on the mod, then refreshes the table by itself', async ({ page }) => {
      const { problems } = watch(page);
      const job = (state: string, extra: object = {}) => ({
        id: 'j9', kind: 'UPDATE', state, actor: 'admin', createdAt: '2026-01-03T10:00:00Z', completedAt: null, completed: 0, total: 1, currentFile: null, detail: null,
        operations: [{ fileName: 'create-6.0.6.jar', replaces: 'create-6.0.4.jar', replacesSha512: 'a', size: 1 }],
        agentResponding: true, cancellable: false, rollbackable: false, publication: null, ...extra,
      });
      const steps = [job('WAITING_FOR_SERVER_STOP'), job('COMPLETED', { completedAt: '2026-01-03T10:05:00Z', completed: 1, rollbackable: true })];
      const seen = { jobPolls: 0, checks: 0 };
      await page.route(JOBS, (route) => {
        const body = { allowed: true, agentCanUpdate: true, jobs: [steps[Math.min(seen.jobPolls++, steps.length - 1)]] };
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
      });
      await page.route('**/ui/api/servers/s1/mod-updates/check', (route) => {
        seen.checks++;
        return route.fulfill({ status: 204 });
      });
      await page.route('**/ui/api/servers/s1/mod-updates', async (route) => {
        const view = await (await route.fetch()).json();
        const applied = seen.jobPolls >= 2;
        const rechecked = seen.checks > 0;
        const entries = view.entries.map((e: { sha512: string }) =>
          rechecked && e.sha512 === 'a' ? { ...e, status: 'UP_TO_DATE', installedVersion: '6.0.6', stable: undefined, prerelease: undefined } : e,
        );
        return route.fulfill({ json: { ...view, entries, stale: applied && !rechecked, checkedAt: rechecked ? '2026-01-03T10:06:00Z' : view.checkedAt } });
      });

      await page.goto('/ui/servers/s1/updates');
      const row = page.locator('#updates-table tr', { hasText: 'create-1.21.1-6.0.4' });
      const progress = page.locator('#in-progress');

      await expect(progress).toContainText('Waiting for the Minecraft server to stop');
      await expect(row).toContainText('Update pending');
      await expect(row.getByRole('checkbox')).toHaveCount(0);

      await expect(row).toContainText('Up to date', { timeout: 15_000 });
      await expect(row).toContainText('6.0.6');
      await expect(progress).toHaveCount(0);
      await expect(page.getByText('The mods changed since the last check')).toHaveCount(0);
      expect(seen.checks).toBe(1);
      expect((await new AxeBuilder({ page }).analyze()).violations.map((v) => v.id)).toEqual([]);
      expect(problems).toEqual([]);
    });

    test('a preview with problems lists them and offers no approval', async ({ page }) => {
      await page.route(PLANS, (route) =>
        route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ problems: ['create.jar would overwrite a file that is not being updated'] }) }),
      );
      await page.goto('/ui/servers/s1/updates');
      await page.getByRole('button', { name: /Select all stable updates/ }).click();

      await page.getByRole('button', { name: /^Preview 1 update$/ }).click();

      await expect(page.getByRole('alert')).toContainText('would overwrite a file');
      await expect(page.getByRole('button', { name: 'Approve and apply' })).toHaveCount(0);
    });

    for (const viewport of VIEWPORTS) {
      test(`the summary totals every status once and stays readable on ${viewport.name}`, async ({ page }) => {
        const { problems, external } = watch(page);
        await page.setViewportSize({ width: viewport.width, height: viewport.height });
        await page.route(VIEW, (route) => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(SUMMARY_VIEW) }));
        await page.route(JOBS, (route) => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(IDLE_JOBS) }));
        const totals = () =>
          page.locator('#summary .col').evaluateAll((cards) =>
            Object.fromEntries(cards.map((card) => [card.querySelector('dt')!.textContent!.trim(), Number(card.querySelector('dd')!.textContent!.trim())])),
          );

        await page.goto('/ui/servers/s1/updates');

        await expect(page.locator('#summary')).toBeVisible();
        await expect.poll(totals).toEqual(SUMMARY_TOTALS);
        for (const label of Object.keys(SUMMARY_TOTALS)) {
          await expect(page.locator('#summary dt', { hasText: new RegExp(`^${label}$`) })).toBeVisible();
        }
        const layout = await page.locator('#summary .col').evaluateAll((cards) => {
          const width = document.documentElement.clientWidth;
          const boxes = cards.map((card) => card.getBoundingClientRect());
          const labels = cards.map((card) => card.querySelector('dt') as HTMLElement);
          const crosses = (a: DOMRect, b: DOMRect) => a.left < b.right - 0.5 && b.left < a.right - 0.5 && a.top < b.bottom - 0.5 && b.top < a.bottom - 0.5;
          return {
            pageOverflow: document.documentElement.scrollWidth - width,
            outside: boxes.filter((box) => box.left < 0 || box.right > width).length,
            overlapping: boxes.filter((box, i) => boxes.some((other, j) => j > i && crosses(box, other))).length,
            clipped: labels.filter((label) => label.scrollWidth > label.clientWidth).length,
            smallestLabelPx: Math.min(...labels.map((label) => parseFloat(getComputedStyle(label).fontSize))),
          };
        });
        expect(layout).toMatchObject({ pageOverflow: 0, outside: 0, overlapping: 0, clipped: 0 });
        expect(layout.smallestLabelPx).toBeGreaterThanOrEqual(12);

        // 36 mods are two pages; the cards keep counting all of them.
        await page.getByRole('button', { name: 'Next' }).click();
        await expect(page.getByText('Page 2 of 2')).toBeVisible();
        await expect.poll(totals).toEqual(SUMMARY_TOTALS);
        expect((await new AxeBuilder({ page }).analyze()).violations.map((v) => v.id)).toEqual([]);
        expect(problems).toEqual([]);
        expect(external).toEqual([]);
      });
    }
  });
}
