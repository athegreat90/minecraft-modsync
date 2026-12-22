import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';

// Browser checks for session expiry, return navigation and access denial on the built SPA. The mock server
// (e2e/mock-server.mjs) serves the application; the session, sign-in and classification endpoints are answered by the
// fixtures of each scenario, so the sign-in cannot reach a real account. The live checks at the end run only against a
// real ModSync server that was started with a short session timeout for the expiry check:
//   E2E_REAL_URL=http://localhost:8080 E2E_REAL_PASSWORD=... E2E_REAL_SESSION_WAIT_MS=65000 npm run test:e2e -- session-recovery

const SESSION = '**/ui/api/session';
const CLASSIFY = '**/ui/api/servers/s1/classification';
const SIGN_IN_FIELDS = { user: 'fixture-admin', password: 'fixture-password' };
const SERVER_PATH = '/servers/s1?sort=name';
const SERVER = `/ui${SERVER_PATH}`;
const REFUSED_COPY = 'The server refused the request.';
const VIEWPORTS = [
  { name: 'mobile', width: 375, height: 740 },
  { name: 'desktop', width: 1280, height: 900 },
] as const;

/**
 * Answers the session and sign-in endpoints the way the server does. Returns the server-side session so a scenario can end it.
 * The sign-in form is a native POST, so it is answered with the redirect the server sends.
 */
async function serveAccount(page: Page, signedIn: boolean): Promise<{ signedIn: boolean }> {
  const session = { signedIn };
  await page.route(SESSION, async (route) => {
    const body = session.signedIn ? JSON.stringify({ username: SIGN_IN_FIELDS.user, role: 'ADMIN' }) : '';
    await route.fulfill({ status: session.signedIn ? 200 : 401, contentType: 'application/json', body });
  });
  await page.route('**/login', async (route) => {
    if (route.request().method() !== 'POST') {
      return route.continue();
    }
    const form = new URLSearchParams(route.request().postData() ?? '');
    const ok = form.get('username') === SIGN_IN_FIELDS.user && form.get('password') === SIGN_IN_FIELDS.password;
    session.signedIn = session.signedIn || ok;
    await route.fulfill({ status: 302, headers: { Location: ok ? '/ui' : '/ui/login?error' } });
  });
  return session;
}

/** Signs in through the sign-in form with the fixture account. */
async function signIn(page: Page, password = SIGN_IN_FIELDS.password): Promise<void> {
  await page.getByLabel('Username').fill(SIGN_IN_FIELDS.user);
  await page.getByLabel('Password').fill(password);
  await page.getByRole('button', { name: 'Sign in' }).click();
}

/** Opens the classification form of the first mod and types a reason, as an administrator would before approving. */
async function prepareApproval(page: Page): Promise<void> {
  await page.getByRole('button', { name: 'Classify', exact: true }).first().click();
  await page.locator('#classify-form input[formcontrolname="reason"]').fill('Checked by hand');
}

async function approve(page: Page): Promise<void> {
  await page.locator('#classify-form').getByRole('button', { name: 'Approve', exact: true }).click();
}

/** Answers an Approve like the server: it is accepted only when the client echoed the XSRF cookie. Counts every attempt. */
async function serveApprovals(page: Page): Promise<{ writes: number }> {
  const counter = { writes: 0 };
  await page.route(CLASSIFY, async (route) => {
    counter.writes += 1;
    const echoed = (await route.request().headerValue('x-xsrf-token')) !== null;
    await route.fulfill({ status: echoed ? 200 : 403, contentType: 'application/json', body: '' });
  });
  return counter;
}

for (const viewport of VIEWPORTS) {
  test.describe(`session recovery at ${viewport.name} width`, () => {
    test.beforeEach(async ({ page }) => {
      await page.setViewportSize({ width: viewport.width, height: viewport.height });
    });

    test('an expired session on Approve asks for sign-in with the page, then returns to it once', async ({ page }) => {
      const account = await serveAccount(page, true);
      let writes = 0;
      await page.route(CLASSIFY, async (route) => {
        writes += 1;
        account.signedIn = false;
        await route.fulfill({ status: 401, contentType: 'application/json', body: '' });
      });
      await page.goto(SERVER);
      await prepareApproval(page);

      await approve(page);

      await expect(page).toHaveURL(/\/ui\/login\?/);
      const signInUrl = new URL(page.url());
      expect(signInUrl.searchParams.has('expired')).toBe(true);
      expect(signInUrl.searchParams.get('returnUrl')).toBe(SERVER_PATH);
      await expect(page.locator('.alert')).toBeFocused();
      expect((await new AxeBuilder({ page }).analyze()).violations.map((v) => v.id)).toEqual([]);

      await signIn(page);

      await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
      expect(writes, 'the refused Approve is not sent again after sign-in').toBe(1);
    });

    test('Approve after both the XSRF and the session cookies are gone asks for sign-in once, then returns once', async ({ page, context }) => {
      const account = await serveAccount(page, true);
      const approvals = await serveApprovals(page);
      await page.goto(SERVER);
      await context.addCookies([{ name: 'XSRF-TOKEN', value: 'fixture-token', domain: 'localhost', path: '/' }]);
      await prepareApproval(page);
      await context.clearCookies();
      account.signedIn = false; // The server session cookie is gone too, so the session check answers 401.

      await approve(page);

      await expect(page).toHaveURL(/\/ui\/login\?/);
      const signInUrl = new URL(page.url());
      expect(signInUrl.searchParams.has('expired')).toBe(true);
      expect(signInUrl.searchParams.get('returnUrl')).toBe(SERVER_PATH);
      await expect(page.locator('.alert')).toBeFocused();

      await signIn(page);

      await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
      await page.reload();
      await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
      await expect(page.getByRole('button', { name: 'Classify', exact: true }).first()).toBeVisible();
      await page.goBack();
      await expect(page.getByLabel('Username')).toBeVisible();
      expect(page.url(), 'the sign-in entry in history carries no return target').not.toContain('returnUrl');
      await page.goForward();
      await expect(page.getByRole('button', { name: 'Classify', exact: true }).first()).toBeVisible();
      await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
      expect(approvals.writes, 'the refused Approve is never sent again by sign-in, refresh or history').toBe(1);
    });

    test('a refused Approve with a live session keeps the page and focuses the alert', async ({ page, context }) => {
      const account = await serveAccount(page, true);
      const approvals = await serveApprovals(page);
      await page.goto(SERVER);
      await context.addCookies([{ name: 'XSRF-TOKEN', value: 'fixture-token', domain: 'localhost', path: '/' }]);
      await prepareApproval(page);
      await context.clearCookies({ name: 'XSRF-TOKEN' }); // Only the XSRF cookie goes; the session is still live.

      await approve(page);

      const alert = page.locator('.alert-danger[role="alert"]').first();
      await expect(alert).toBeFocused();
      await expect(alert).toContainText(REFUSED_COPY);
      await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
      expect(account.signedIn).toBe(true);
      expect(approvals.writes, 'the refused Approve is not sent again').toBe(1);
    });

    test('a forbidden Approve by an account that is not an administrator says so and offers sign-in', async ({ page }) => {
      await serveAccount(page, true);
      await page.goto(SERVER);
      let writes = 0;
      await page.route(CLASSIFY, async (route) => {
        writes += 1;
        await route.fulfill({ status: 403, body: '' });
      });
      await page.route(SESSION, async (route) => route.fulfill({ status: 403, body: '' }));
      await prepareApproval(page);

      await approve(page);

      await expect(page).toHaveURL(/\/ui\/login\?denied/);
      expect(new URL(page.url()).searchParams.has('expired')).toBe(false);
      await expect(page.locator('.alert')).toContainText('not an administrator');
      await expect(page.locator('.alert')).toBeFocused();
      expect(writes, 'a denied Approve is not sent again').toBe(1);
    });
  });
}

test.describe('session recovery on the browser side', () => {
  test('an anonymous direct load asks for sign-in and opens the page with its query after sign-in', async ({ page }) => {
    await serveAccount(page, false);

    await page.goto(SERVER);

    await expect(page).toHaveURL(/\/ui\/login\?/);
    expect(new URL(page.url()).searchParams.get('returnUrl')).toBe(SERVER_PATH);
    await expect(page.locator('#classify-form')).toHaveCount(0);
    await signIn(page);
    await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
  });

  test('an external return target is ignored and the start page opens after sign-in', async ({ page }) => {
    await serveAccount(page, false);
    await page.goto(`/ui/login?returnUrl=${encodeURIComponent('https://evil.example/servers/s1')}`);

    await signIn(page);

    await expect(page).toHaveURL(/\/ui\/?$/);
    await expect(page.getByRole('button', { name: 'Sign out' })).toBeVisible();
    expect(page.url()).not.toContain('evil');
  });

  test('a dot-segment return target is ignored and the signed-in start page opens after sign-in', async ({ page }) => {
    await serveAccount(page, false);
    await page.goto(`/ui/login?returnUrl=${encodeURIComponent('/servers/..')}`);

    await signIn(page);

    await expect(page).toHaveURL(/\/ui\/?$/);
    await expect(page.getByRole('button', { name: 'Sign out' })).toBeVisible();
  });

  test('a session the server revoked answers with a sign-in redirect, which asks for sign-in once and returns to the page', async ({ page }) => {
    const account = await serveAccount(page, true);
    let writes = 0;
    await page.route(SESSION, async (route) => {
      if (account.signedIn) {
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ username: SIGN_IN_FIELDS.user, role: 'ADMIN' }) });
      } else {
        await route.fulfill({ status: 302, headers: { Location: '/ui/login?expired' } });
      }
    });
    await page.route(CLASSIFY, async (route) => {
      writes += 1;
      account.signedIn = false;
      await route.fulfill({ status: 302, headers: { Location: '/ui/login?expired' } });
    });
    await page.goto(SERVER);
    await prepareApproval(page);

    await approve(page);

    await expect(page).toHaveURL(/\/ui\/login\?/);
    const signInUrl = new URL(page.url());
    expect(signInUrl.searchParams.has('expired')).toBe(true);
    expect(signInUrl.searchParams.get('returnUrl')).toBe(SERVER_PATH);
    await expect(page.locator('.alert')).toBeFocused();

    await signIn(page);

    await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
    expect(writes, 'the refused Approve is not sent again after sign-in').toBe(1);
  });

  test('Back after an expired session does not return to the protected page', async ({ page }) => {
    const account = await serveAccount(page, true);
    await page.route(CLASSIFY, async (route) => {
      account.signedIn = false;
      await route.fulfill({ status: 401, contentType: 'application/json', body: '' });
    });
    await page.goto(SERVER);
    await prepareApproval(page);

    await approve(page);
    await expect(page).toHaveURL(/\/ui\/login\?/);
    await page.goBack();

    await expect(page).not.toHaveURL(/\/servers\/s1/);
  });

  test('a session check that fails with a server error keeps the page closed, and the retry opens it', async ({ page }) => {
    const account = await serveAccount(page, true);
    let failing = true;
    await page.route(SESSION, async (route) => {
      if (failing) {
        await route.fulfill({ status: 500, body: '' });
      } else {
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ username: SIGN_IN_FIELDS.user, role: 'ADMIN' }) });
      }
    });

    await page.goto(SERVER);

    await expect(page).toHaveURL(/\/ui\/login\?unavailable/);
    await expect(page.locator('.alert')).toContainText('could not be checked');
    await expect(page.locator('.alert')).toBeFocused();
    await expect(page.locator('#classify-form')).toHaveCount(0);
    expect(account.signedIn, 'a failed check does not end the session').toBe(true);

    failing = false;
    await page.getByRole('link', { name: 'Try again' }).click();

    await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
    await expect(page.getByRole('button', { name: 'Classify', exact: true }).first()).toBeVisible();
  });

  test('a failed sign-in keeps the return target for the retry', async ({ page }) => {
    await serveAccount(page, false);
    await page.goto(`/ui/login?returnUrl=${encodeURIComponent(SERVER_PATH)}`);

    await signIn(page, 'wrong-fixture-password');
    await expect(page).toHaveURL(/\/ui\/login\?error/);
    await expect(page.locator('.alert')).toContainText('Sign-in failed');
    await expect(page.locator('.alert')).toBeFocused();

    await signIn(page);
    await expect(page).toHaveURL(/\/ui\/servers\/s1\?sort=name$/);
  });
});

const realUrl = process.env['E2E_REAL_URL'];
const realUser = process.env['E2E_REAL_USER'] ?? 'admin';
const realPassword = process.env['E2E_REAL_PASSWORD'] ?? '';
const realSessionWaitMs = Number(process.env['E2E_REAL_SESSION_WAIT_MS'] ?? 0);

test.describe('real server session recovery', () => {
  test.skip(!realUrl, 'E2E_REAL_URL is not set');
  test.describe.configure({ mode: 'serial' });

  test('an anonymous page request is redirected to sign-in with the page as its return target', async ({ context }) => {
    const response = await context.request.get(`${realUrl}/ui/users?page=2`, { maxRedirects: 0, headers: { accept: 'text/html' } });

    expect(response.status()).toBe(302);
    const location = new URL(response.headers()['location'], realUrl);
    expect(location.origin).toBe(new URL(realUrl ?? '').origin);
    expect(location.pathname).toBe('/ui/login');
    expect(location.searchParams.get('returnUrl')).toBe('/users?page=2');
  });

  test('a session that really expires sends the page to sign-in, then back to the page', async ({ page }) => {
    test.skip(!realSessionWaitMs, 'E2E_REAL_SESSION_WAIT_MS is not set; the server must run with a short session timeout');
    // The wait alone can exceed Playwright's 30 s default, so this test's budget is the wait plus a margin for the steps around it.
    test.setTimeout(realSessionWaitMs + 60_000);

    await page.goto(`${realUrl}/ui/login`);
    await page.getByLabel('Username').fill(realUser);
    await page.getByLabel('Password').fill(realPassword);
    await page.getByRole('button', { name: 'Sign in' }).click();
    // Wait until the sign-in has completed before navigating away, so the navigation does not interrupt it.
    await expect(page).toHaveURL(/\/ui\/?$/);

    // From here on the test only reads: it never sends a write to the live session.
    await page.goto(`${realUrl}/ui/users?page=2`);
    await expect(page).toHaveURL(/\/ui\/users\?page=2$/);

    await new Promise((resolve) => setTimeout(resolve, realSessionWaitMs));
    await page.reload();

    await expect(page).toHaveURL(/\/ui\/login\?returnUrl=/);
    await page.getByLabel('Username').fill(realUser);
    await page.getByLabel('Password').fill(realPassword);
    await page.getByRole('button', { name: 'Sign in' }).click();
    await expect(page).toHaveURL(/\/ui\/users\?page=2$/);
  });
});
