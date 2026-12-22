import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Router, RouterOutlet, provideRouter, type Routes } from '@angular/router';
import { beforeEach, describe, expect, it } from 'vitest';
import { SessionService } from './session';
import { sessionGuard } from './session.guard';

@Component({ template: '' })
class Destination {}

/** Stands in for the sign-in page: these guard tests check where the browser is sent and what is restored, not the page itself. */
@Component({ template: '' })
class SignInStub {}

@Component({ imports: [RouterOutlet], template: '<router-outlet />' })
class Host {}

const ROUTES: Routes = [
  { path: 'login', component: SignInStub },
  {
    path: '',
    canActivate: [sessionGuard],
    children: [
      { path: '', component: Destination },
      { path: 'servers/:id', component: Destination },
      { path: 'servers/:id/updates', component: Destination },
      { path: 'users', component: Destination },
      { path: 'users/new', component: Destination },
      { path: 'users/:id', component: Destination },
      { path: 'user-created', component: Destination },
      { path: 'account', component: Destination },
    ],
  },
  { path: '**', redirectTo: '' },
];

const SESSION = '/ui/api/session';
const ADMIN = { username: 'admin', role: 'ADMIN' };
const UNAUTHORIZED = { status: 401, statusText: 'Unauthorized' };
const PAGE = '/servers/abc?sort=name';

/** Lets queued navigations and HTTP callbacks run. This waits one macrotask (`setTimeout`), so tests must not fake timers. */
const tick = () => new Promise<void>((resolve) => setTimeout(resolve));

/**
 * Starts a browser page load of `url` in a fresh application. Component state is lost, as on a real page load, while
 * `sessionStorage` (tab-scoped) survives.
 */
async function load(url: string) {
  TestBed.resetTestingModule();
  TestBed.configureTestingModule({ providers: [provideRouter(ROUTES), provideHttpClient(), provideHttpClientTesting()] });
  TestBed.createComponent(Host).autoDetectChanges();
  const http = TestBed.inject(HttpTestingController);
  const router = TestBed.inject(Router);
  const sessions = TestBed.inject(SessionService);
  void router.navigateByUrl(url);
  await tick();
  return { http, router, sessions };
}

describe('return to the protected page after sign-in', () => {
  beforeEach(() => sessionStorage.clear());

  it('an anonymous deep link asks for sign-in and opens the same page, query and fragment included, after sign-in', async () => {
    const deep = `${PAGE}#top`;
    const anonymous = await load(deep);
    anonymous.http.expectOne(SESSION).flush(null, UNAUTHORIZED);
    await tick();
    expect(new URL(anonymous.router.url, 'http://app.test').pathname).toBe('/login');

    const signedIn = await load('/');
    signedIn.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(signedIn.router.url).toBe(deep);
  });

  it('the return target is used once, so the next visit to the start page stays there', async () => {
    const anonymous = await load(PAGE);
    anonymous.http.expectOne(SESSION).flush(null, UNAUTHORIZED);
    await tick();
    const first = await load('/');
    first.http.expectOne(SESSION).flush(ADMIN);
    await tick();
    expect(first.router.url).toBe(PAGE);

    const later = await load('/');
    later.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(later.router.url).toBe('/');
  });

  it('a signed-in visit to another page discards the return target, so a later start-page visit stays on the start page', async () => {
    const anonymous = await load(PAGE);
    anonymous.http.expectOne(SESSION).flush(null, UNAUTHORIZED);
    await tick();

    const elsewhere = await load('/users');
    elsewhere.http.expectOne(SESSION).flush(ADMIN);
    await tick();
    expect(elsewhere.router.url).toBe('/users');

    const start = await load('/');
    start.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(start.router.url).toBe('/');
  });
});

describe('stored return target', () => {
  const KEY = 'modsync.returnTarget';
  beforeEach(() => sessionStorage.clear());

  it.each([
    ['malformed', 'not json'],
    ['a future timestamp', JSON.stringify({ url: PAGE, owner: null, at: Date.now() + 60_000 })],
    ['a stale timestamp', JSON.stringify({ url: PAGE, owner: null, at: Date.now() - 16 * 60_000 })],
    ['an invalid target', JSON.stringify({ url: '/servers/..', owner: null, at: Date.now() })],
    ['missing its owner', JSON.stringify({ url: PAGE, at: Date.now() })],
  ])('a record that is %s is removed and not used', async (_kind, stored) => {
    sessionStorage.setItem(KEY, stored);
    const start = await load('/');
    start.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(start.router.url).toBe('/');
    expect(sessionStorage.getItem(KEY)).toBeNull();
  });

  it('a target bound to another account is removed and is not used by this one', async () => {
    sessionStorage.setItem(KEY, JSON.stringify({ url: PAGE, owner: 'someone-else', at: Date.now() }));
    const start = await load('/');
    start.http.expectOne(SESSION).flush(ADMIN);
    await tick();

    expect(start.router.url).toBe('/');
    expect(sessionStorage.getItem(KEY)).toBeNull();
  });
});

describe('session check that fails for another reason', () => {
  beforeEach(() => sessionStorage.clear());

  it('opens the sign-in page with a retry for the requested page, not the page, and stores no target', async () => {
    const check = await load(PAGE);
    check.http.expectOne(SESSION).flush(null, { status: 500, statusText: 'Server Error' });
    await tick();

    const url = new URL(check.router.url, 'http://app.test');
    expect(url.pathname).toBe('/login');
    expect(url.searchParams.has('unavailable')).toBe(true);
    expect(url.searchParams.get('returnUrl')).toBe(PAGE);
    expect(sessionStorage.getItem('modsync.returnTarget')).toBeNull();
    check.http.verify();
  });

  it('a denial clears an earlier pending target', async () => {
    const anonymous = await load(PAGE);
    anonymous.http.expectOne(SESSION).flush(null, UNAUTHORIZED);
    await tick();

    const denied = await load('/users');
    denied.http.expectOne(SESSION).flush(null, { status: 403, statusText: 'Forbidden' });
    await tick();
    expect(new URL(denied.router.url, 'http://app.test').searchParams.has('denied')).toBe(true);

    const start = await load('/');
    start.http.expectOne(SESSION).flush(ADMIN);
    await tick();
    expect(start.router.url).toBe('/');
  });
});

describe('session probe', () => {
  it.each([500, 0])('a session check that fails with %i leaves an existing session in place', (status) => {
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    const http = TestBed.inject(HttpTestingController);
    const sessions = TestBed.inject(SessionService);
    sessions.refresh().subscribe();
    http.expectOne(SESSION).flush(ADMIN);
    expect(sessions.signedIn()).toBe(true);

    sessions.refresh().subscribe();
    http.expectOne(SESSION).flush(null, { status, statusText: '' });

    expect(sessions.signedIn()).toBe(true);
    http.verify();
  });
});
