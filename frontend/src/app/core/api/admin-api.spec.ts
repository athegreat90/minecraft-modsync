import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it } from 'vitest';
import { AdminApi, describeError } from './admin-api';

describe('AdminApi', () => {
  let api: AdminApi;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    api = TestBed.inject(AdminApi);
    http = TestBed.inject(HttpTestingController);
  });

  it('sends only the filters that are set when listing users', () => {
    api.users({ q: 'ann', role: '', status: 'disabled', page: 2 }).subscribe();

    const request = http.expectOne((r) => r.url === '/ui/api/users');
    expect(request.request.params.get('q')).toBe('ann');
    expect(request.request.params.get('status')).toBe('disabled');
    expect(request.request.params.get('page')).toBe('2');
    expect(request.request.params.has('role')).toBe(false);
  });

  it('encodes identifiers placed in the path', () => {
    api.user('a/b').subscribe();

    expect(http.expectOne('/ui/api/users/a%2Fb').request.method).toBe('GET');
  });

  it('puts the policy in the request body', () => {
    api.setPolicy('s1', 'TRUSTED_AUTO').subscribe();

    const request = http.expectOne('/ui/api/servers/s1/publication-policy');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ policy: 'TRUSTED_AUTO' });
  });

  it('always sends the confirmation when revoking devices', () => {
    api.revokeDevices('u1').subscribe();

    expect(http.expectOne('/ui/api/users/u1/revoke-devices').request.body).toEqual({ confirm: true });
  });
});

describe('describeError', () => {
  it('prefers the message the server supplied', () => {
    const error = new HttpErrorResponse({ status: 422, error: { code: 'INVALID_PASSWORD', message: 'Passwords need 16 to 256 characters.' } });

    expect(describeError(error)).toBe('Passwords need 16 to 256 characters.');
  });

  it('explains maintenance mode for a bare 409', () => {
    expect(describeError(new HttpErrorResponse({ status: 409 }))).toContain('maintenance');
  });

  it('falls back to a generic message for anything else', () => {
    expect(describeError(new Error('boom'))).toBe('Something went wrong. Try again.');
  });

  // The codes, statuses and messages are the ones the server sends (Support.kt).
  it.each([
    ['PROVIDER_NOT_FOUND', 502, 'Unknown provider project', /not (be )?(found|known)|unknown|no longer/i, /check|choose|classify|remove|verify/i],
    ['PROVIDER_ERROR', 502, 'The provider did not return a usable response', /usable|invalid|unexpected|error/i, /try again|retry/i],
    ['PROVIDER_RATE_LIMITED', 429, 'Provider rate limit reached', /rate limit/i, /wait/i],
    ['PROVIDER_TIMEOUT', 504, 'The provider did not answer in time', /in time|too long|timed? ?out/i, /try again|retry/i],
    ['PROVIDER_UNAVAILABLE', 503, 'The provider is temporarily unavailable', /unavailable/i, /try again|retry/i],
  ])('names the provider, cause and next action for %s', (code, status, message, cause, action) => {
    const text = describeError(new HttpErrorResponse({ status, error: { code, message, correlationId: 'c1' } }));

    expect(text).toMatch(/provider/i);
    expect(text).toMatch(cause);
    expect(text).toMatch(action);
    expect(text).not.toContain(code);
  });

  it.each([
    ['SOMETHING_NEW', 503],
    // A name every object inherits is not a known code.
    ['constructor', 502],
  ])('keeps the server message for the unknown code %s', (code, status) => {
    expect(describeError(new HttpErrorResponse({ status, error: { code, message: 'As the server said.' } }))).toBe('As the server said.');
  });
});
