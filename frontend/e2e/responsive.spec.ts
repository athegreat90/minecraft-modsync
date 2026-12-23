import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';

const THEMES = ['dark', 'amoled'] as const;

const PAGES = [
  { name: 'login', path: '/ui/login' },
  { name: 'overview', path: '/ui/' },
  { name: 'server', path: '/ui/servers/s1' },
  { name: 'mod-updates', path: '/ui/servers/s1/updates' },
  { name: 'my-mods', path: '/ui/user-created?edit=1' },
  { name: 'users', path: '/ui/users' },
  { name: 'user-new', path: '/ui/users/new' },
  { name: 'user-detail', path: '/ui/users/u1' },
  { name: 'account', path: '/ui/account' },
] as const;

// The spec's viewport list, the pixels just below and above each Bootstrap breakpoint, and landscape phones/tablet.
const WIDTHS = [320, 375, 390, 575, 576, 767, 768, 991, 992, 1199, 1200, 1399, 1400, 1440, 1920, 2560, 3440];
const LANDSCAPE = [
  { width: 568, height: 320 },
  { width: 844, height: 390 },
  { width: 1024, height: 768 },
];
// Contrast needs a real browser, but a full axe run per page and viewport is slow: run it at one width per layout.
const AXE_WIDTHS = new Set([320, 375, 768, 1440]);
// Target sizes are checked at a phone, a tablet and a desktop width.
const TARGET_WIDTHS = new Set([375, 768, 1440]);
const SHOTS = process.env['E2E_SCREENSHOTS'];

/**
 * WCAG 2.5.8 on the rendered page. A target below 24x24 CSS px fails when its 24px circle meets another target or the circle
 * of another undersized one. Links inside a sentence are exempt. A drawn checkbox or radio must itself be 24px. A label is
 * part of its control's target. Disabled controls are not targets.
 */
async function targetViolations(page: Page): Promise<{ checked: number; violations: string[] }> {
  return page.evaluate(() => {
    // Leaves out what takes no pointer input. Of the 1px controls only the unfocused skip link and `.btn-check` inputs
    // are visually hidden on purpose (the latter's label is the target); any other is measured.
    const drawn = (element: Element) => {
      const box = element.getBoundingClientRect();
      return !element.matches('.btn-check, .visually-hidden-focusable:not(:focus-within)')
        && element.checkVisibility({ visibilityProperty: true }) && getComputedStyle(element).pointerEvents !== 'none' && box.width > 0 && box.height > 0;
    };
    const selector = 'a[href], button, input, select, textarea, summary, [role="button"], [tabindex]:not([tabindex="-1"])';
    const targets = [...document.querySelectorAll<HTMLInputElement>(selector)].flatMap((element) => {
      const boxes = element.matches(':disabled') ? [] : [element, ...(element.labels ?? [])].filter(drawn).map((e) => e.getBoundingClientRect());
      if (boxes.length === 0) {
        return [];
      }
      const { left, top, width, height } = boxes[0];
      return [{
        boxes,
        x: left + width / 2,
        y: top + height / 2,
        small: width < 24 || height < 24,
        toggle: drawn(element) && element.matches('[type="checkbox"], [type="radio"]'),
        inSentence: getComputedStyle(element).display === 'inline' && [...element.parentElement!.childNodes].some((n) => n.nodeType === Node.TEXT_NODE && /\p{L}/u.test(n.textContent ?? '')),
        // Id or tag and classes only: markup, text and attribute values stay out of the test report.
        name: `${element.id || [element.localName, ...element.classList].join('.')} ${+width.toFixed(2)}x${+height.toFixed(2)}`,
      }];
    });
    const distance = (x: number, y: number, box: DOMRect) => Math.hypot(Math.max(box.left - x, 0, x - box.right), Math.max(box.top - y, 0, y - box.bottom));
    const violations = targets
      .filter((t) => t.small && !t.inSentence)
      .filter((t) => t.toggle || targets.some((o) => o !== t && (o.boxes.some((b) => distance(t.x, t.y, b) < 12) || (o.small && Math.hypot(t.x - o.x, t.y - o.y) < 24))))
      .map((t) => t.name);
    return { checked: targets.length, violations };
  });
}

async function expectTargetSizes(page: Page): Promise<void> {
  const { checked, violations } = await targetViolations(page);
  expect(checked, 'targets found').toBeGreaterThan(0);
  expect(violations, 'undersized targets without 24px spacing').toEqual([]);
}

test('the target-size check applies the spacing circle, the sentence exception and real checkbox sizes', async ({ page }) => {
  const at = (id: string, left: number, size = 16) => `<button id="${id}" style="position:absolute;left:${left}px;top:0;width:${size}px;height:${size}px;padding:0;border:0"></button>`;
  await page.setContent(
    at('alone', 0) +
      // Its circle meets the large rectangle.
      at('near-large', 100) + at('large', 118, 40) +
      // Neither circle meets the other rectangle, but the circles overlap.
      at('pair-a', 200) + at('pair-b', 220) +
      '<input id="box" type="checkbox" style="position:absolute;left:300px;top:0;width:16px;height:16px;margin:0">' +
      // No rounding tolerance: one layout unit (1/64px) short of 24 is undersized.
      at('just-under', 400, 23.984375) + at('crowding', 423.984375, 40) +
      // A 1px control still counts.
      at('dot', 500, 1) + at('dot-neighbour', 505, 40) +
      // Disabled, the unfocused skip link and a `.btn-check` input are no targets, however close to one.
      '<button disabled style="position:absolute;left:600px;top:0;width:16px;height:16px;padding:0;border:0"></button>' +
      '<a class="visually-hidden-focusable" href="#" style="position:absolute;left:614px;top:0;width:1px;height:1px"></a>' +
      '<input class="btn-check" type="checkbox" style="position:absolute;left:616px;top:0;width:1px;height:1px;margin:0">' +
      at('beside-excluded', 618, 40) +
      '<p style="position:absolute;top:100px">Read <a href="#">this</a> first.</p>',
  );

  expect((await targetViolations(page)).violations).toEqual(['near-large 16x16', 'pair-a 16x16', 'pair-b 16x16', 'box 16x16', 'just-under 23.98x23.98', 'dot 1x1']);
});

async function open(page: Page, path: string, theme: string): Promise<string[]> {
  const violations: string[] = [];
  await page.addInitScript((id) => localStorage.setItem('modsync.theme', id), theme);
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => {
      (window as unknown as { __csp: string[] }).__csp = [...((window as unknown as { __csp?: string[] }).__csp ?? []), `${event.violatedDirective} ${event.blockedURI}`];
    });
  });
  page.on('console', (message) => message.type() === 'error' && violations.push(message.text()));
  await page.goto(path);
  await page.waitForLoadState('networkidle');
  return violations;
}

async function cspViolations(page: Page): Promise<string[]> {
  return page.evaluate(() => (window as unknown as { __csp?: string[] }).__csp ?? []);
}

for (const theme of THEMES) {
  for (const route of PAGES) {
    test.describe(`${route.name} in ${theme}`, () => {
      const sizes = [...WIDTHS.map((width) => ({ width, height: 900 })), ...LANDSCAPE];
      for (const size of sizes) {
        test(`${size.width}x${size.height}: no overflow, no CSP violation${AXE_WIDTHS.has(size.width) && size.height === 900 ? ', axe clean' : ''}${TARGET_WIDTHS.has(size.width) && size.height === 900 ? ', 24px targets' : ''}`, async ({ page }) => {
          await page.setViewportSize(size);
          const errors = await open(page, route.path, theme);

          await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
          const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
          expect(overflow, 'horizontal overflow in px').toBeLessThanOrEqual(0);
          expect(await cspViolations(page)).toEqual([]);
          expect(errors.filter((e) => !e.includes('favicon'))).toEqual([]);

          if (AXE_WIDTHS.has(size.width) && size.height === 900) {
            const result = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa', 'wcag22aa']).analyze();
            expect(result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join(' | ')}`)).toEqual([]);
          }
          if (SHOTS && AXE_WIDTHS.has(size.width) && size.height === 900) {
            mkdirSync(join(SHOTS, theme), { recursive: true });
            await page.screenshot({ path: join(SHOTS, theme, `${route.name}-${size.width}.png`), fullPage: true });
          }
          if (TARGET_WIDTHS.has(size.width) && size.height === 900) {
            await expectTargetSizes(page);
            // Closed disclosures hide their targets: open them and check again.
            await page.locator('details').evaluateAll((all) => all.forEach((d) => d.setAttribute('open', '')));
            const history = page.locator('#publication-history[aria-expanded="false"]');
            if ((await history.count()) > 0) {
              await history.click();
              await expect(page.locator('#publication-attempts')).toBeVisible();
            }
            await expectTargetSizes(page);
          }
        });
      }
    });
  }
}

test.describe('theme behaviour', () => {
  test('AMOLED paints true black and the choice survives a reload', async ({ page }) => {
    await page.goto('/ui/account');
    await page.locator('label', { hasText: 'AMOLED Black' }).click();

    await expect(page.locator('html')).toHaveAttribute('data-theme', 'amoled');
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(0, 0, 0)');
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundImage)).toBe('none');
    await expect(page.locator('meta[name="theme-color"]')).toHaveAttribute('content', '#000000');

    await page.reload();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'amoled');
    await expect(page.getByRole('radio', { name: 'AMOLED Black' })).toBeChecked();
  });

  test('the saved theme is applied before Angular starts (no flash)', async ({ page }) => {
    await page.addInitScript(() => localStorage.setItem('modsync.theme', 'amoled'));
    await page.route(/\/ui\/(main|chunk)-.*\.js$/, (route) => route.abort());
    await page.goto('/ui/login');

    await expect(page.locator('html')).toHaveAttribute('data-theme', 'amoled');
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(0, 0, 0)');
  });

  test('the theme switch needs no reload and no API call', async ({ page }) => {
    await page.goto('/ui/login');
    await page.waitForLoadState('networkidle');
    const requests: string[] = [];
    page.on('request', (request) => requests.push(request.url()));
    await page.locator('label', { hasText: 'AMOLED' }).click();

    await expect(page.locator('html')).toHaveAttribute('data-theme', 'amoled');
    expect(requests).toEqual([]);
  });

  test('another tab changing the theme is followed', async ({ context }) => {
    const first = await context.newPage();
    const second = await context.newPage();
    await first.goto('/ui/login');
    await second.goto('/ui/login');

    await second.locator('label', { hasText: 'AMOLED' }).click();

    await expect(first.locator('html')).toHaveAttribute('data-theme', 'amoled');
  });

  test('the navigation drawer opens below lg and is a sidebar from lg', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 800 });
    await page.goto('/ui/');
    const menu = page.getByRole('button', { name: 'Menu' });
    await expect(page.getByRole('navigation', { name: 'Main' })).toBeHidden();
    await menu.click();
    await expect(menu).toHaveAttribute('aria-expanded', 'true');
    await expect(page.getByRole('navigation', { name: 'Main' })).toBeVisible();

    await page.setViewportSize({ width: 1200, height: 800 });
    await expect(menu).toBeHidden();
    await expect(page.getByRole('navigation', { name: 'Main' })).toBeVisible();
  });

  test('the sign-in page does not shift when the provider buttons arrive late', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.addInitScript(() => {
      (window as unknown as { __cls: number }).__cls = 0;
      new PerformanceObserver((list) => {
        for (const entry of list.getEntries() as unknown as { hadRecentInput: boolean; value: number }[]) {
          if (!entry.hadRecentInput) (window as unknown as { __cls: number }).__cls += entry.value;
        }
      }).observe({ type: 'layout-shift', buffered: true });
    });
    await page.route('**/ui/api/sso/providers', async (route) => {
      await new Promise((resolve) => setTimeout(resolve, 400));
      await route.continue();
    });
    await page.goto('/ui/login');
    await expect(page.getByRole('link', { name: 'Continue with Google' })).toBeVisible();

    expect(await page.evaluate(() => (window as unknown as { __cls: number }).__cls)).toBe(0);
  });

  test('controls meet the 44px touch target', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 800 });
    await page.goto('/ui/users');
    for (const control of await page.locator('main .btn, main .form-control, main .form-select').all()) {
      const box = await control.boundingBox();
      expect(box?.height ?? 0, await control.innerHTML()).toBeGreaterThanOrEqual(43.5);
    }
  });
});
