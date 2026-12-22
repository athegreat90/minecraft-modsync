import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router, RouterOutlet, convertToParamMap, provideRouter, type Routes } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { readXsrfToken } from '../../core/auth/csrf';
import { sessionGuard } from '../../core/auth/session.guard';
import { Login } from './login';

describe('readXsrfToken', () => {
  it('extracts the token from the cookie string', () => {
    expect(readXsrfToken('a=1; XSRF-TOKEN=abc%3D; b=2')).toBe('abc=');
  });

  it('returns an empty string when the cookie is absent', () => {
    expect(readXsrfToken('a=1')).toBe('');
  });
});

describe('Login', () => {
  it('posts the credentials form to the server login endpoint', () => {
    TestBed.configureTestingModule({ providers: [provideRouter([])] });
    const fixture = TestBed.createComponent(Login);
    fixture.detectChanges();

    const form: HTMLFormElement = fixture.nativeElement.querySelector('form');

    expect(form.getAttribute('action')).toBe('/login');
    expect(form.method).toBe('post');
    expect(form.querySelector('input[name="username"]')).not.toBeNull();
    expect(form.querySelector('input[name="password"]')).not.toBeNull();
  });
});

describe('Login pending state', () => {
  it('shows Signing in… from the submit until the page is restored, and a restored page can sign in again', () => {
    TestBed.configureTestingModule({ providers: [provideRouter([])] });
    const fixture = TestBed.createComponent(Login);
    fixture.detectChanges();
    const form: HTMLFormElement = fixture.nativeElement.querySelector('form');
    const button: HTMLButtonElement = form.querySelector('button[type="submit"]')!;
    form.addEventListener('submit', (event) => event.preventDefault());

    form.dispatchEvent(new Event('submit', { cancelable: true }));
    fixture.detectChanges();
    expect(button.disabled).toBe(true);
    expect(button.getAttribute('aria-busy')).toBe('true');
    expect(button.textContent).toContain('Signing in…');

    window.dispatchEvent(new Event('pageshow'));
    fixture.detectChanges();
    expect(button.disabled).toBe(false);
    expect(button.getAttribute('aria-busy')).toBeNull();
  });
});

describe('Login notice roles', () => {
  it.each([
    ['error', 'alert'],
    ['denied', 'alert'],
    ['csrf', 'alert'],
    ['sso', 'alert'],
    ['logout', 'status'],
    ['expired', 'status'],
  ])('announces the %s marker with role="%s"', (marker, role) => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { snapshot: { queryParamMap: convertToParamMap({ [marker]: '' }) } } },
      ],
    });
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(Login);
    fixture.detectChanges();
    http.expectOne('/ui/api/sso/providers').flush({ providers: [] });

    expect((fixture.nativeElement as HTMLElement).querySelector('.alert')?.getAttribute('role')).toBe(role);
  });
});

describe('Login notices', () => {
  it.each([
    ['error', 'Sign-in failed. Check your username and password.'],
    ['denied', 'This account is not an administrator. Sign in with an administrator account.'],
    ['csrf', 'The page was out of date. Please sign in again.'],
  ])('shows the message for the %s marker', (marker, message) => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { snapshot: { queryParamMap: convertToParamMap({ [marker]: '' }) } } },
      ],
    });
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(Login);
    fixture.detectChanges();
    http.expectOne('/ui/api/sso/providers').flush({ providers: [] });

    expect((fixture.nativeElement as HTMLElement).querySelector('.alert')?.textContent).toContain(message);
  });
});

@Component({ template: '' })
class Destination {}

@Component({ imports: [RouterOutlet], template: '<router-outlet />' })
class Host {}

const ROUTES: Routes = [
  { path: 'login', component: Login },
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

const PAGE = '/servers/abc?sort=name';
const ADMIN = { username: 'admin', role: 'ADMIN' };

/** Lets queued navigations and HTTP callbacks run. This waits one macrotask (`setTimeout`), so only `Date` may be faked here. */
const tick = () => new Promise<void>((resolve) => setTimeout(resolve));

/** Starts a browser page load of `url`: component state is lost, while `sessionStorage` (tab-scoped) is kept. */
async function load(url: string) {
  TestBed.resetTestingModule();
  TestBed.configureTestingModule({ providers: [provideRouter(ROUTES), provideHttpClient(), provideHttpClientTesting()] });
  const fixture = TestBed.createComponent(Host);
  fixture.autoDetectChanges();
  void TestBed.inject(Router).navigateByUrl(url);
  await tick();
  return { http: TestBed.inject(HttpTestingController), router: TestBed.inject(Router), element: fixture.nativeElement as HTMLElement };
}

/** Answers the sign-in options that the sign-in page asks for when it opens. */
async function answerProviders(http: HttpTestingController): Promise<void> {
  http.match('/ui/api/sso/providers').forEach((request) => request.flush({ providers: [] }));
  await tick();
}

/** Completes a sign-in: the browser lands on the start page, whose guard asks the server once; returns the resulting URL. */
async function landAfterSignIn(): Promise<string> {
  const page = await load('/');
  page.http.expectOne('/ui/api/session').flush(ADMIN);
  await tick();
  return page.router.url;
}

describe('Login return target and expiry notice', () => {
  beforeEach(() => sessionStorage.clear());
  afterEach(() => vi.useRealTimers());

  it('keeps a valid return target through a failed sign-in and restores it on the retry', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(first.http);

    const failed = await load('/login?error');
    await answerProviders(failed.http);
    expect(failed.element.querySelector('.alert')?.textContent).toContain('Sign-in failed');

    expect(await landAfterSignIn()).toBe(PAGE);
  });

  it.each(['/users?page=2&q=ann', '/user-created?sort=name'])('restores the valid return target %s with its query state', async (target) => {
    const page = await load(`/login?returnUrl=${encodeURIComponent(target)}`);
    await answerProviders(page.http);

    expect(await landAfterSignIn()).toBe(target);
  });

  it.each([
    ['an external address', 'https://evil.example/servers/abc'],
    ['a protocol-relative address', '//evil.example/servers/abc'],
    ['a backslash address', '/\\evil.example/servers/abc'],
    ['another scheme', 'javascript:alert(1)'],
    ['the sign-in page itself', '/login'],
    ['an API address', '/ui/api/servers/abc'],
    ['an unknown page', '/not-a-page'],
    ['a malformed encoding', '/servers/abc/%E0%A4%A'],
    ['a sensitive parameter', '/servers/abc?token=secret-value'],
    ['a parent segment', '/servers/..'],
    ['a current segment', '/users/.'],
    ['an encoded parent segment', '/servers/%2e%2e'],
    ['a double slash inside the path', '/servers//abc'],
    ['a trailing slash', '/users/'],
    ['a matrix parameter', '/servers/abc;x=1'],
    ['a control character in the query', '/users?q=a%0Ab'],
    ['a repeated query key', '/users?page=1&page=2'],
    ['an encoded slash in a query value', '/users?q=a%2Fb'],
  ])('sends the user to the start page for %s', async (_kind, target) => {
    const page = await load(`/login?returnUrl=${encodeURIComponent(target)}`);
    await answerProviders(page.http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('a sign-in page opened without a return target sends the signed-in user to the start page', async () => {
    const page = await load('/login');
    await answerProviders(page.http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('an explicit sign-out forgets the return target, so the next account does not land on it', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(first.http);

    const signedOut = await load('/login?logout');
    await answerProviders(signedOut.http);
    expect(signedOut.element.querySelector('.alert')?.textContent).toContain('You have been signed out.');

    expect(await landAfterSignIn()).toBe('/');
  });

  it('a return target left for a day is ignored', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-12-01T09:00:00Z'));
    const page = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(page.http);

    vi.setSystemTime(new Date('2026-12-02T09:00:00Z'));

    expect(await landAfterSignIn()).toBe('/');
  });

  it('reloading the sign-in page does not renew an expired return target', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-12-01T09:00:00Z'));
    const url = `/login?returnUrl=${encodeURIComponent(PAGE)}`;
    await answerProviders((await load(url)).http);

    vi.setSystemTime(new Date('2026-12-01T09:05:00Z'));
    await answerProviders((await load(url)).http);
    vi.setSystemTime(new Date('2026-12-01T09:16:00Z'));
    await answerProviders((await load(url)).http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('a reload inside the window keeps the original expiry, so the target still opens before it', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-12-01T09:00:00Z'));
    const url = `/login?returnUrl=${encodeURIComponent(PAGE)}`;
    await answerProviders((await load(url)).http);

    vi.setSystemTime(new Date('2026-12-01T09:05:00Z'));
    await answerProviders((await load(url)).http);
    vi.setSystemTime(new Date('2026-12-01T09:08:00Z'));

    expect(await landAfterSignIn()).toBe(PAGE);
  });

  it('the expired notice takes focus, so the reason for the sign-in page is announced', async () => {
    const page = await load('/login?expired');
    await answerProviders(page.http);

    expect(document.activeElement).toBe(page.element.querySelector('.alert'));
  });

  it('an invalid return target clears an earlier valid one', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent('/users?page=1')}`);
    await answerProviders(first.http);

    const invalid = await load(`/login?returnUrl=${encodeURIComponent('/servers/..')}`);
    await answerProviders(invalid.http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('a plain sign-in page visit clears an earlier target', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(first.http);

    const plain = await load('/login');
    await answerProviders(plain.http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('a denial clears an earlier target', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(first.http);

    const denied = await load('/login?denied');
    await answerProviders(denied.http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('a CSRF retry keeps the earlier target, as a failed sign-in does', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(first.http);

    const retry = await load('/login?csrf');
    await answerProviders(retry.http);

    expect(await landAfterSignIn()).toBe(PAGE);
  });

  it('a session that ended in this tab does not re-arm its target from the sign-in address', async () => {
    const page = await load(`/login?expired&returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(page.http);

    expect(await landAfterSignIn()).toBe('/');
  });

  it('an unavailable session check keeps the stored target and offers a retry to the requested page', async () => {
    const first = await load(`/login?returnUrl=${encodeURIComponent(PAGE)}`);
    await answerProviders(first.http);

    const unavailable = await load(`/login?unavailable&returnUrl=${encodeURIComponent('/users?page=2')}`);
    await answerProviders(unavailable.http);
    const retry = Array.from(unavailable.element.querySelectorAll('a')).find((link) => link.textContent?.trim() === 'Try again');

    expect(unavailable.element.querySelector('.alert')?.textContent).toContain('could not be checked');
    expect(retry?.getAttribute('href')).toBe('/ui/users?page=2');
    expect(await landAfterSignIn()).toBe(PAGE);
  });

  it.each([
    ['a literal key', 'returnUrl'],
    ['a percent-encoded key', '%72eturnUrl'],
  ])('submitting the sign-in form removes returnUrl (%s) from the address bar and keeps the other markers', async (_kind, key) => {
    const page = await load('/login?error');
    await answerProviders(page.http);
    window.history.replaceState(null, '', `/login?${key}=${encodeURIComponent(PAGE)}&error`);
    const form: HTMLFormElement = page.element.querySelector('form')!;
    form.addEventListener('submit', (event) => event.preventDefault());

    form.dispatchEvent(new Event('submit', { cancelable: true }));

    expect(window.location.search).toBe('?error');
    window.history.replaceState(null, '', '/');
  });
});
