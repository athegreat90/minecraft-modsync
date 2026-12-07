import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';

const THEMES = ['dark', 'amoled'] as const;
const SIZES = [
  { name: 'mobile', width: 375, height: 800 },
  { name: 'desktop', width: 1440, height: 900 },
] as const;
const REEVALUATE = '**/ui/api/servers/s1/reevaluate';

/** Collects what a real user would never see go wrong: console errors, uncaught errors and failed requests. */
function watch(page: Page): string[] {
  const problems: string[] = [];
  page.on('console', (message) => message.type() === 'error' && problems.push(`console: ${message.text()}`));
  page.on('pageerror', (error) => problems.push(`pageerror: ${error.message}`));
  page.on('requestfailed', (request) => problems.push(`failed: ${request.url()}`));
  return problems;
}

/** The re-evaluate button; its accessible name changes while it is busy. */
function reevaluate(page: Page) {
  return page.getByRole('button', { name: /Re-evaluate now|Evaluating…/ });
}

/** Holds a POST until `release()` is called, and counts how many reached the network. */
async function hold(page: Page, url: string) {
  let release: () => void = () => undefined;
  const gate = new Promise<void>((resolve) => (release = resolve));
  const seen = { count: 0 };
  await page.route(url, async (route) => {
    seen.count++;
    await gate;
    await route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  return { seen, release };
}

for (const theme of THEMES) {
  for (const size of SIZES) {
    test.describe(`loading states, ${theme}, ${size.name}`, () => {
      test.beforeEach(async ({ page }) => {
        await page.setViewportSize(size);
        await page.addInitScript((id) => localStorage.setItem('modsync.theme', id), theme);
      });

      test('shows a spinner at once, keeps the size, sends one request for rapid clicks and recovers', async ({ page }) => {
        const problems = watch(page);
        const { seen, release } = await hold(page, REEVALUATE);
        await page.goto('/ui/servers/s1');
        const button = reevaluate(page);
        await expect(button).toBeEnabled();
        const before = await button.boundingBox();

        await button.evaluate((element: HTMLButtonElement) => {
          element.click();
          element.click();
          element.click();
        });

        await expect(button).toHaveAttribute('aria-busy', 'true');
        await expect(button).toBeDisabled();
        await expect(button.locator('.spinner-border')).toBeVisible();
        await expect(button).toContainText('Evaluating…');
        const during = await button.boundingBox();
        expect(during?.width).toBeCloseTo(before?.width ?? 0, 0);
        expect(during?.height).toBeCloseTo(before?.height ?? 0, 0);
        // Another action stays usable while this one runs.
        await expect(page.getByRole('button', { name: 'Save' })).toBeEnabled();

        release();
        await expect(page.getByText('Re-evaluation requested.')).toBeVisible();
        await expect(button).toBeEnabled();
        await expect(button).not.toHaveAttribute('aria-busy', 'true');
        expect(seen.count).toBe(1);
        expect(problems).toEqual([]);
      });

      test('a failed request enables the button again and says why', async ({ page }) => {
        const problems = watch(page);
        await page.route(REEVALUATE, (route) =>
          route.fulfill({ status: 422, contentType: 'application/json', body: JSON.stringify({ code: 'X', message: 'Refused.' }) }),
        );
        await page.goto('/ui/servers/s1');
        const button = reevaluate(page);

        await button.click();

        await expect(page.getByText('Refused.')).toBeVisible();
        await expect(button).toBeEnabled();
        // The browser logs the 422 itself; anything else is a real problem.
        expect(problems.filter((p) => !p.includes('422'))).toEqual([]);
      });

      test('has no axe violations while a command is pending', async ({ page }) => {
        await hold(page, REEVALUATE);
        await page.goto('/ui/servers/s1');
        await reevaluate(page).click();
        await expect(page.getByRole('button', { name: /Evaluating/ })).toBeVisible();

        const result = await new AxeBuilder({ page }).analyze();

        expect(result.violations.map((v) => `${v.id}: ${v.nodes.length}`)).toEqual([]);
      });
    });
  }
}
