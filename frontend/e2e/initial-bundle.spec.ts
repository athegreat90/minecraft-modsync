import { expect, test } from '@playwright/test';

// Same value and unit (1 kB = 1000 bytes) as the `initial` budget warning in angular.json.
const LIMIT_BYTES = 350_000;

test('keeps the initial CSS and JS of the login page within 350 kB', async ({ page, request }) => {
  const login = await request.get('/ui/login');
  expect(login.status()).toBe(200);
  expect(login.headers()['content-type']).toContain('text/html');

  // Parsed without running it, so only what the build wrote counts: lazy routes and runtime additions do not, and
  // neither does the unbundled classic theme-init.js.
  const { base, scripts, styles } = await page.evaluate((html) => {
    const document = new DOMParser().parseFromString(html, 'text/html');
    const refs = (selector: string, attribute: string) =>
      Array.from(document.querySelectorAll(selector), (element) => element.getAttribute(attribute) ?? '');
    return {
      base: document.querySelector('base')?.getAttribute('href') ?? '',
      scripts: [...refs('script[type="module"][src]', 'src'), ...refs('link[rel="modulepreload"]', 'href')],
      styles: refs('link[rel="stylesheet"]', 'href'),
    };
  }, await login.text());
  expect(scripts, 'module scripts in the login HTML').not.toHaveLength(0);
  expect(styles, 'stylesheets in the login HTML').not.toHaveLength(0);

  const baseUrl = new URL(base, login.url());
  const assets = new Map<string, string>();
  for (const ref of scripts) assets.set(new URL(ref, baseUrl).href, 'text/javascript');
  for (const ref of styles) assets.set(new URL(ref, baseUrl).href, 'text/css');

  const composition = await Promise.all(
    Array.from(assets, async ([url, type]) => {
      const response = await request.get(url);
      const path = new URL(url).pathname;
      expect(response.status(), path).toBe(200);
      expect(response.headers()['content-type'], path).toContain(type);
      const bytes = (await response.body()).byteLength;
      expect(bytes, path).toBeGreaterThan(0);
      return { path, bytes };
    }),
  );

  const total = composition.reduce((sum, asset) => sum + asset.bytes, 0);
  const report = composition
    .sort((a, b) => b.bytes - a.bytes)
    .map((asset) => `${asset.bytes} B  ${asset.path}`)
    .join('\n');
  expect(total, `initial total ${total} B, limit ${LIMIT_BYTES} B\n${report}`).toBeLessThanOrEqual(LIMIT_BYTES);
});
