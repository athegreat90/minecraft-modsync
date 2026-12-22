import { HttpClient, HttpErrorResponse, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { NavigationStart, Router, provideRouter, type Routes } from '@angular/router';
import { beforeEach, describe, expect, it } from 'vitest';
import { SessionService } from '../auth/session';
import { sessionGuard } from '../auth/session.guard';
import { unauthorizedInterceptor } from './unauthorized.interceptor';

@Component({ template: '' })
class Destination {}

const ROUTES: Routes = [
  { path: 'login', component: Destination },
  {
    path: '',
    canActivate: [sessionGuard],
    children: [
      { path: '', component: Destination },
      { path: 'servers/:id', component: Destination },
      { path: 'users', component: Destination },
    ],
  },
  { path: '**', redirectTo: '' },
];

const SESSION = '/ui/api/session';
const CLASSIFY = '/ui/api/servers/abc/classification';
const PAGE = '/servers/abc?sort=name';
const ADMIN = { username: 'admin', role: 'ADMIN' };
const OTHER_ADMIN = { username: 'other-admin', role: 'ADMIN' };
const UNAUTHORIZED = { status: 401, statusText: 'Unauthorized' };
const FORBIDDEN = { status: 403, statusText: 'Forbidden' };

/** Lets queued navigations and HTTP callbacks run. This waits one macrotask (`setTimeout`), so tests must not fake timers. */
const tick = () => new Promise<void>((resolve) => setTimeout(resolve));

/** Builds a fresh application with the interceptor installed. `sessionStorage` is the tab's, so it survives between calls. */
function setup() {
  TestBed.resetTestingModule();
  TestBed.configureTestingModule({
    providers: [provideRouter(ROUTES), provideHttpClient(withInterceptors([unauthorizedInterceptor])), provideHttpClientTesting()],
  });
  return {
    http: TestBed.inject(HttpTestingController),
    client: TestBed.inject(HttpClient),
    router: TestBed.inject(Router),
    sessions: TestBed.inject(SessionService),
  };
}

type Harness = ReturnType<typeof setup>;

/** Opens a page the way a signed-in administrator would: the guard asks the server once, then the page loads. */
async function openPage(h: Harness, url: string): Promise<void> {
  void h.router.navigateByUrl(url);
  await tick();
  h.http.expectOne(SESSION).flush(ADMIN);
  await tick();
}

/** Leaves an administrator on [PAGE], then ends the session: the write is refused and the session check answers 401. */
async function expireOnWrite(): Promise<Harness> {
  const h = setup();
  await openPage(h, PAGE);
  h.client.put(CLASSIFY, {}).subscribe({ error: () => undefined });
  h.http.expectOne(CLASSIFY).flush(null, UNAUTHORIZED);
  h.http.expectOne(SESSION).flush(null, UNAUTHORIZED);
  await tick();
  return h;
}

describe('unauthorizedInterceptor: requests it does not judge', () => {
  beforeEach(() => sessionStorage.clear());

  it.each(['/elsewhere/data', '/ui/api/sso/providers', '/ui/api/session?fresh=1'])(
    'a refusal from %s starts no session check and keeps the session',
    async (url) => {
      const h = setup();
      await openPage(h, PAGE);
      h.client.get(url).subscribe({ error: () => undefined });

      h.http.expectOne(url).flush(null, UNAUTHORIZED);
      await tick();

      expect(h.http.match((request) => request.url.startsWith('/ui/api/session'))).toHaveLength(0);
      expect(h.sessions.signedIn()).toBe(true);
      expect(h.router.url).toBe(PAGE);
      h.http.verify();
    },
  );
});

describe('unauthorizedInterceptor: an ended session', () => {
  beforeEach(() => sessionStorage.clear());

  it.each([401, 403])(
    'a write answered %i on an ended session returns to sign-in with the current page, and is not replayed',
    async (status) => {
      const h = setup();
      await openPage(h, PAGE);
      let failure: HttpErrorResponse | undefined;
      h.client.put(CLASSIFY, {}).subscribe({ error: (error: HttpErrorResponse) => (failure = error) });

      h.http.expectOne(CLASSIFY).flush(null, { status, statusText: '' });
      h.http.expectOne(SESSION).flush(null, UNAUTHORIZED);
      await tick();

      const url = new URL(h.router.url, 'http://app.test');
      expect(url.pathname).toBe('/login');
      expect(url.searchParams.has('expired')).toBe(true);
      expect(url.searchParams.get('returnUrl')).toBe(PAGE);
      expect(h.sessions.signedIn()).toBe(false);
      expect(failure?.status).toBe(status);
      h.http.verify();
    },
  );

  it('concurrent expired responses share one session check and one sign-in transition, and keep the original page', async () => {
    const h = setup();
    await openPage(h, PAGE);
    let navigations = 0;
    h.router.events.subscribe((event) => {
      if (event instanceof NavigationStart) navigations += 1;
    });
    const reads = ['/ui/api/servers/abc', '/ui/api/servers/abc/entries', '/ui/api/overview'];
    for (const url of reads) {
      h.client.get(url).subscribe({ error: () => undefined });
    }

    for (const url of reads) {
      h.http.expectOne(url).flush(null, UNAUTHORIZED);
    }
    const checks = h.http.match(SESSION);
    expect(checks).toHaveLength(1);
    checks[0].flush(null, UNAUTHORIZED);
    await tick();

    expect(navigations).toBe(1);
    const url = new URL(h.router.url, 'http://app.test');
    expect(url.pathname).toBe('/login');
    expect(url.searchParams.get('returnUrl')).toBe(PAGE);
    h.http.verify();
  });

  it('a forbidden write on a session that still answers keeps the administrator on the page', async () => {
    const h = setup();
    await openPage(h, PAGE);
    let failure: HttpErrorResponse | undefined;
    h.client.put(CLASSIFY, {}).subscribe({ error: (error: HttpErrorResponse) => (failure = error) });

    h.http.expectOne(CLASSIFY).flush(null, FORBIDDEN);
    h.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(failure?.status).toBe(403);
    expect(h.router.url).toBe(PAGE);
    expect(h.sessions.signedIn()).toBe(true);
    h.http.verify();
  });

  it('a forbidden write by an account that is not an administrator is a denial, not an expired session', async () => {
    const h = setup();
    await openPage(h, PAGE);
    h.client.put(CLASSIFY, {}).subscribe({ error: () => undefined });

    h.http.expectOne(CLASSIFY).flush(null, FORBIDDEN);
    h.http.expectOne(SESSION).flush(null, FORBIDDEN);
    await tick();

    const url = new URL(h.router.url, 'http://app.test');
    expect(url.pathname).toBe('/login');
    expect(url.searchParams.has('denied')).toBe(true);
    expect(url.searchParams.has('expired')).toBe(false);
    expect(h.sessions.signedIn()).toBe(false);
    h.http.verify();
  });

  it.each([500, 0])('a %i from the server does not check the session or end it', async (status) => {
    const h = setup();
    await openPage(h, PAGE);
    let failures = 0;
    h.client.put(CLASSIFY, {}).subscribe({ error: () => (failures += 1) });

    h.http.expectOne(CLASSIFY).flush(null, { status, statusText: '' });
    await tick();

    expect(failures).toBe(1);
    expect(h.router.url).toBe(PAGE);
    expect(h.sessions.signedIn()).toBe(true);
    h.http.verify();
  });

  it('another administrator who signs in after an expiry is not sent back to the expired page', async () => {
    await expireOnWrite();

    const next = setup();
    void next.router.navigateByUrl('/');
    await tick();
    next.http.expectOne(SESSION).flush(OTHER_ADMIN);
    await tick();

    expect(next.router.url).toBe('/');
    next.http.verify();
  });

  it('the same administrator who signs in again after an expiry returns to the page once, with no replayed write', async () => {
    await expireOnWrite();

    const next = setup();
    void next.router.navigateByUrl('/');
    await tick();
    next.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(next.router.url).toBe(PAGE);
    next.http.verify();
  });
});
