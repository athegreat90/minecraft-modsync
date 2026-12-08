import { expect, test, type Page } from '@playwright/test';

const THEMES = ['dark', 'amoled'] as const;
const WIDTHS = [375, 768, 1440];
// Spanish letters live in the latin subset; the Polish and Hungarian ones force the latin-ext file.
const SAMPLE = 'áéíóúüñ¿¡ ÁÉÍÓÚÜÑ Łódź őű';

/** Computed family and weight of the first element that matches the selector. */
async function typeOf(page: Page, selector: string): Promise<string> {
  return page.locator(selector).first().evaluate((el) => `${getComputedStyle(el).fontFamily.split(',')[0].replaceAll('"', '')} ${getComputedStyle(el).fontWeight}`);
}

/** The fonts Chromium actually painted the element with, which the computed CSS string cannot tell. */
async function paintedFonts(page: Page, selector: string): Promise<string[]> {
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('DOM.enable');
  await cdp.send('CSS.enable');
  const { root } = await cdp.send('DOM.getDocument');
  const { nodeId } = await cdp.send('DOM.querySelector', { nodeId: root.nodeId, selector });
  const { fonts } = await cdp.send('CSS.getPlatformFontsForNode', { nodeId });
  return fonts.map((font) => `${font.familyName} custom=${font.isCustomFont}`);
}

/** Opens a page in a theme and records every request and console error until the fonts have settled. */
async function open(page: Page, path: string, theme: string): Promise<{ requests: string[]; errors: string[] }> {
  const requests: string[] = [];
  const errors: string[] = [];
  page.on('request', (request) => requests.push(request.url()));
  page.on('console', (message) => message.type() === 'error' && errors.push(message.text()));
  await page.addInitScript((id) => localStorage.setItem('modsync.theme', id), theme);
  await page.goto(path);
  await page.waitForLoadState('networkidle');
  await page.evaluate(() => document.fonts.ready);
  return { requests, errors };
}

for (const theme of THEMES) {
  for (const width of WIDTHS) {
    test(`server page in ${theme} at ${width}px renders in self-hosted Roboto`, async ({ page, baseURL }) => {
      await page.setViewportSize({ width, height: 900 });
      const { requests, errors } = await open(page, '/ui/servers/s1', theme);

      expect(await typeOf(page, 'body')).toBe('Roboto 400');
      expect(await typeOf(page, 'h1')).toBe('Roboto 700');
      expect(await typeOf(page, 'h2')).toBe('Roboto 600');
      expect(await typeOf(page, '.nav-link')).toBe('Roboto 500');
      expect(await typeOf(page, '.btn')).toBe('Roboto 500');
      expect(await typeOf(page, 'td')).toBe('Roboto 400');
      expect(await typeOf(page, 'code')).toContain('SFMono-Regular');

      await page.locator('h1').evaluate((el, text) => (el.textContent = text), SAMPLE);
      await page.evaluate((text) => document.fonts.load('700 16px Roboto', text), SAMPLE);
      await expect.poll(() => paintedFonts(page, 'h1')).toEqual(['Roboto custom=true']);

      expect(requests.filter((url) => new URL(url).origin !== new URL(baseURL!).origin)).toEqual([]);
      expect(requests.filter((url) => url.endsWith('.woff2')).length).toBeGreaterThan(0);
      expect(errors).toEqual([]);
    });
  }

  test(`sign-in page in ${theme} loads the font from this server only`, async ({ page, baseURL }) => {
    const { requests, errors } = await open(page, '/ui/login', theme);

    expect(await typeOf(page, 'input')).toBe('Roboto 400');
    expect(await typeOf(page, '.form-label')).toBe('Roboto 500');
    const faces = await page.evaluate(() => [...document.fonts].filter((face) => face.status === 'loaded').map((face) => face.family.replaceAll('"', '')));
    expect(faces).toContain('Roboto');
    expect(requests.filter((url) => new URL(url).origin !== new URL(baseURL!).origin)).toEqual([]);
    expect(errors).toEqual([]);
  });
}
