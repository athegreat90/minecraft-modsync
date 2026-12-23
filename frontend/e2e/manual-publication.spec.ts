import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Locator, type Page, type Route } from '@playwright/test';

// Previewing, confirming and cancelling a manual publication on the built SPA. The mock server serves the application; the
// server page and both publication endpoints are answered here, from one small state that only a confirmed preview changes.

const SERVER = '/ui/servers/s1';
const PAGE_API = '**/ui/api/servers/s1';
const VIEWPORTS = [
  { name: 'narrow phone', width: 320, height: 812 },
  { name: 'desktop', width: 1440, height: 900 },
] as const;
const FILES = [
  { fileName: `${'unbroken'.repeat(20)}.jar`, sha512: 'a'.repeat(128), classification: 'BOTH_REQUIRED', source: 'MODRINTH', change: 'UNCHANGED' },
  { fileName: 'private-build.jar', sha512: 'b'.repeat(128), classification: 'SERVER_ONLY', source: 'MANUAL', change: 'ADDED' },
];
const REMOVED = { fileName: 'dropped.jar', sha512: 'c'.repeat(128), classification: 'CLIENT_REQUIRED' };

interface Backend {
  revision: number;
  previews: number;
  /** Preview ids of every publish request that reached the server, in order. */
  readonly publishes: string[];
  /** Runs before a preview is answered; a scenario holds the answer here. */
  beforePreview: () => Promise<void>;
  /** Answers a publish request; publishes the preview unless a scenario replaces it. */
  publish: (route: Route) => Promise<void>;
}

/** Serves server `s1` at revision 3 with two scanned files, and records every publication request. */
async function serve(page: Page): Promise<Backend> {
  const backend: Backend = {
    revision: 3,
    previews: 0,
    publishes: [],
    beforePreview: () => Promise.resolve(),
    publish: async (route) => {
      backend.revision += 1;
      await route.fulfill({ json: { revision: backend.revision } });
    },
  };
  await page.route(PAGE_API, async (route) => {
    const response = await route.fetch();
    const fixture = await response.json();
    const entries = FILES.map(({ fileName, sha512, classification }) => ({ ...fixture.entries[1], fileName, sha512, classification, userCreated: null }));
    const history = Array.from({ length: backend.revision - 3 }, (_, i) => ({
      id: 100 + i,
      scanId: 'scan-2',
      policy: 'MANUAL',
      outcome: 'PUBLISHED',
      revision: backend.revision - i,
      detail: `Published manually (preview ${backend.publishes.at(-1)})`,
      actor: 'admin-id',
      createdAt: '2026-11-14T12:00:00Z',
    }));
    await route.fulfill({ response, json: { ...fixture, policy: 'MANUAL', entries, unreviewed: 0, pending: 0, manifestRevision: backend.revision, history } });
  });
  await page.route(`${PAGE_API}/manual-publication/preview`, async (route) => {
    backend.previews += 1;
    const id = backend.previews;
    await backend.beforePreview();
    await route
      .fulfill({
        json: {
          previewId: `preview-${id}`,
          serverId: 's1',
          serverName: 'Survival',
          minecraftVersion: '1.21.1',
          loader: 'fabric',
          loaderVersion: '0.16.9',
          scanId: 'scan-2',
          currentRevision: backend.revision,
          revision: backend.revision + 1,
          unchanged: false,
          blockers: [],
          files: FILES,
          removed: [REMOVED],
        },
      })
      .catch(() => undefined); // The page may have left before a held answer was released.
  });
  await page.route(`${PAGE_API}/manual-publication/publish`, async (route) => {
    backend.publishes.push((route.request().postDataJSON() as { previewId: string }).previewId);
    await backend.publish(route);
  });
  return backend;
}

/** A promise a scenario resolves when the held answer may go out. */
function gate(): { readonly opened: Promise<void>; readonly open: () => void } {
  let open: () => void = () => undefined;
  const opened = new Promise<void>((resolve) => (open = resolve));
  return { opened, open };
}

function trigger(page: Page): Locator {
  return page.getByRole('button', { name: 'Preview manifest', exact: true });
}

function panel(page: Page, revision = 4): Locator {
  return page.getByRole('region', { name: `Preview of revision ${revision}`, exact: true });
}

function confirmButton(page: Page): Locator {
  return panel(page).getByRole('button', { name: 'Publish revision 4', exact: true });
}

async function openPreview(page: Page): Promise<void> {
  await trigger(page).click();
  await expect(panel(page)).toBeVisible();
}

async function expectNoOverflow(page: Page): Promise<void> {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(overflow, 'horizontal overflow in px').toBeLessThanOrEqual(0);
}

for (const viewport of VIEWPORTS) {
  test(`${viewport.name}: preview, cancel, preview again and publish once by keyboard`, async ({ page }) => {
    await page.setViewportSize(viewport);
    const backend = await serve(page);
    const slowPreview = gate();
    backend.beforePreview = () => slowPreview.opened;
    await page.goto(SERVER);

    await trigger(page).focus();
    await page.keyboard.press('Enter');
    // A pending loading button is named after what it is doing, so it is found by its busy state.
    await expect(page.locator('button[aria-busy="true"]')).toBeDisabled();
    await page.keyboard.press('Enter');
    slowPreview.open();

    await expect(page.getByRole('heading', { name: 'Preview of revision 4' })).toBeFocused();
    expect(backend.previews).toBe(1);
    await expect(panel(page)).toContainText('Survival');
    for (const file of [...FILES, REMOVED]) {
      await expect(panel(page).getByText(file.fileName, { exact: true })).toBeVisible();
      await expect(panel(page).getByText(file.sha512, { exact: true })).toBeVisible();
    }
    await expectNoOverflow(page);
    const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa', 'wcag22aa']).analyze();
    expect(axe.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join(' | ')}`)).toEqual([]);

    await panel(page).getByRole('button', { name: 'Cancel', exact: true }).focus();
    await page.keyboard.press('Enter');
    await expect(panel(page)).toHaveCount(0);
    await expect(trigger(page)).toBeFocused();
    expect(backend.publishes, 'Cancel publishes nothing').toEqual([]);

    await page.keyboard.press('Enter');
    await expect(page.getByRole('heading', { name: 'Preview of revision 4' })).toBeFocused();
    const slowPublish = gate();
    const answer = backend.publish;
    backend.publish = async (route) => {
      await slowPublish.opened;
      await answer(route);
    };
    await confirmButton(page).focus();
    await page.keyboard.press('Enter');
    await expect(panel(page).locator('button[aria-busy="true"]')).toBeDisabled();
    await page.keyboard.press('Enter');
    await page.keyboard.press('Space');
    slowPublish.open();

    await expect(page.getByRole('status').filter({ hasText: 'Revision 4 published.' })).toBeVisible();
    await expect(page.getByText(/manifest r4/)).toBeVisible();
    await expect(panel(page)).toHaveCount(0);
    await expect(trigger(page)).toBeFocused();
    expect(backend.publishes, 'one request, for the second preview').toEqual(['preview-2']);

    await page.reload();
    await page.getByRole('button', { name: /^Publication history/ }).click();
    await expect(page.getByRole('list', { name: 'Publication attempts' }).getByText(/^Published/)).toHaveCount(1);
    await expectNoOverflow(page);
    expect(backend.publishes, 'a reload publishes nothing').toHaveLength(1);
  });
}

test('a stale preview is refused with the reason, and only a new preview can be published', async ({ page }) => {
  const backend = await serve(page);
  const answer = backend.publish;
  const message = 'The server changed since the preview. Preview again.';
  backend.publish = (route) => route.fulfill({ status: 409, json: { code: 'PREVIEW_STALE', message, correlationId: 'fixture' } });
  await page.goto(SERVER);
  await openPreview(page);

  await confirmButton(page).click();

  await expect(page.getByRole('alert').filter({ hasText: message })).toBeVisible();
  await expect(panel(page)).toHaveCount(0);
  await expect(trigger(page)).toBeFocused();
  expect(backend.previews, 'nothing is previewed again unasked').toBe(1);

  backend.publish = answer;
  await openPreview(page);
  await confirmButton(page).click();
  await expect(page.getByRole('status').filter({ hasText: 'Revision 4 published.' })).toBeVisible();
  expect(backend.publishes).toEqual(['preview-1', 'preview-2']);
});

for (const stored of [true, false]) {
  test(`a lost answer is settled from the server state (${stored ? 'published' : 'not published'}), never by a second request`, async ({ page }) => {
    const backend = await serve(page);
    backend.publish = async (route) => {
      backend.revision += stored ? 1 : 0;
      await route.abort('connectionreset');
    };
    await page.goto(SERVER);
    await openPreview(page);

    await confirmButton(page).click();

    const outcome = stored ? page.getByRole('status').filter({ hasText: 'Revision 4 is published.' }) : page.getByRole('alert').filter({ hasText: 'Revision 4 is not published.' });
    await expect(outcome).toBeVisible();
    await expect(panel(page)).toHaveCount(0);
    expect(backend.publishes).toEqual(['preview-1']);
  });
}

test('leaving the page during a slow preview publishes nothing and leaves no preview behind', async ({ page }) => {
  const backend = await serve(page);
  const slowPreview = gate();
  backend.beforePreview = () => slowPreview.opened;
  await page.goto(SERVER);
  await trigger(page).click();
  await expect.poll(() => backend.previews).toBe(1);

  await page.getByRole('link', { name: 'Mod updates' }).click();
  await expect(page.getByRole('heading', { name: 'Mod updates', level: 1 })).toBeVisible();
  slowPreview.open();
  await page.goBack();

  await expect(trigger(page)).toBeEnabled();
  await expect(panel(page)).toHaveCount(0);
  expect(backend.publishes).toEqual([]);
});

/** Answers the session check and the sign-in form the way the server does; a scenario ends the session through the result. */
async function serveAccount(page: Page): Promise<{ signedIn: boolean }> {
  const session = { signedIn: true };
  await page.route('**/ui/api/session', (route) =>
    session.signedIn ? route.fulfill({ json: { username: 'fixture-admin', role: 'ADMIN' } }) : route.fulfill({ status: 401, body: '' }),
  );
  await page.route('**/login', async (route) => {
    if (route.request().method() !== 'POST') {
      return route.continue();
    }
    session.signedIn = true;
    await route.fulfill({ status: 302, headers: { Location: '/ui' } });
  });
  return session;
}

test('a session that ended before the confirmation asks for sign-in and never replays the publication', async ({ page }) => {
  const account = await serveAccount(page);
  const backend = await serve(page);
  backend.publish = async (route) => {
    account.signedIn = false;
    await route.fulfill({ status: 401, body: '' });
  };
  await page.goto(SERVER);
  await openPreview(page);

  await confirmButton(page).click();
  await expect(page).toHaveURL(/\/ui\/login\?/);
  await page.getByLabel('Username').fill('fixture-admin');
  await page.getByLabel('Password').fill('fixture-password');
  await page.getByRole('button', { name: 'Sign in' }).click();

  await expect(page).toHaveURL(/\/ui\/servers\/s1$/);
  await expect(trigger(page)).toBeEnabled();
  await expect(panel(page)).toHaveCount(0);
  expect(backend.publishes, 'the refused publication is not sent again').toEqual(['preview-1']);
  expect(backend.previews).toBe(1);
});

test('a refused publication with a live session keeps the page and focuses the refusal', async ({ page }) => {
  await serveAccount(page);
  const backend = await serve(page);
  backend.publish = (route) => route.fulfill({ status: 403, body: '' });
  await page.goto(SERVER);
  await openPreview(page);

  await confirmButton(page).click();

  const alert = page.locator('.alert-danger[role="alert"]').first();
  await expect(alert).toBeFocused();
  await expect(alert).toContainText('The server refused the request.');
  await expect(page).toHaveURL(/\/ui\/servers\/s1$/);
  await expect(panel(page)).toHaveCount(0);
  expect(backend.publishes).toEqual(['preview-1']);
});
