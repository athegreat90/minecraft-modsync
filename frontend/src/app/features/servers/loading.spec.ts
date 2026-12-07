import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { COMMAND_TIMEOUT_MS } from '../../core/api/command-state';
import { ServerPageView } from './server-page';

let http: HttpTestingController;

const PAGE = {
  info: { id: 's1', name: 'Survival', minecraftVersion: '1.21', loader: 'fabric', loaderVersion: null, inventoryAt: '2026-11-14', publishedRevision: 2, inventoryStale: false },
  policy: 'MANUAL',
  entries: [],
  unreviewed: 0,
  pending: 0,
  manifestRevision: 2,
  manifest: [],
  coverage: null,
  history: [],
};

beforeEach(() => {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])] });
  http = TestBed.inject(HttpTestingController);
});

afterEach(() => vi.useRealTimers());

async function open(): Promise<ComponentFixture<ServerPageView>> {
  const fixture = TestBed.createComponent(ServerPageView);
  fixture.componentRef.setInput('id', 's1');
  fixture.detectChanges();
  http.expectOne('/ui/api/servers/s1').flush(PAGE);
  await fixture.whenStable();
  fixture.detectChanges();
  return fixture;
}

function find(fixture: ComponentFixture<unknown>, label: string): HTMLButtonElement {
  const buttons = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('button'));
  const found = buttons.find((b) => b.textContent?.includes(label));
  if (!found) {
    throw new Error(`No button "${label}"`);
  }
  return found;
}

const busy = (button: HTMLButtonElement) => button.getAttribute('aria-busy') === 'true' && button.disabled && button.querySelector('.spinner-border') !== null;

describe('server page loading states', () => {
  it('shows the spinner at once, sends one request for rapid clicks, and settles on success', async () => {
    const fixture = await open();
    const button = find(fixture, 'Re-evaluate now');

    button.click();
    button.click();
    button.click();
    fixture.detectChanges();

    expect(busy(button)).toBe(true);
    expect(button.textContent).toContain('Evaluating…');
    const request = http.expectOne('/ui/api/servers/s1/reevaluate');
    request.flush({});
    http.expectOne('/ui/api/servers/s1').flush(PAGE);
    await fixture.whenStable();
    fixture.detectChanges();

    expect(busy(button)).toBe(false);
    expect(button.disabled).toBe(false);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Re-evaluation requested.');
  });

  it('keeps unrelated buttons independent while one command runs', async () => {
    const fixture = await open();
    find(fixture, 'Re-evaluate now').click();
    fixture.detectChanges();

    const save = find(fixture, 'Save');
    expect(save.disabled).toBe(false);
    expect(save.getAttribute('aria-busy')).toBeNull();
    save.click();
    fixture.detectChanges();
    expect(busy(save)).toBe(true);
    http.expectOne('/ui/api/servers/s1/reevaluate');
    http.expectOne('/ui/api/servers/s1/publication-policy');
  });

  it('enables the button again after an HTTP error and shows the message', async () => {
    const fixture = await open();
    const button = find(fixture, 'Re-evaluate now');
    button.click();
    http.expectOne('/ui/api/servers/s1/reevaluate').flush({ code: 'X', message: 'Refused.' }, { status: 422, statusText: 'Unprocessable' });
    fixture.detectChanges();

    expect(button.disabled).toBe(false);
    expect(button.getAttribute('aria-busy')).toBeNull();
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Refused.');
  });

  it('gives up after the timeout, tells the administrator and releases the button', async () => {
    const fixture = await open();
    vi.useFakeTimers();
    const button = find(fixture, 'Re-evaluate now');
    button.click();
    http.expectOne('/ui/api/servers/s1/reevaluate');

    vi.advanceTimersByTime(COMMAND_TIMEOUT_MS);
    fixture.detectChanges();

    expect(button.disabled).toBe(false);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('The server took too long to answer. Try again.');
    http.verify();
  });

  it('cancels the request when the page is destroyed', async () => {
    const fixture = await open();
    find(fixture, 'Re-evaluate now').click();
    const request = http.expectOne('/ui/api/servers/s1/reevaluate');

    fixture.destroy();

    expect(request.cancelled).toBe(true);
  });
});
