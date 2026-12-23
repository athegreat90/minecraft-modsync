import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, TestRequest, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ServerPageView } from './server-page';

const PAGE = '/ui/api/servers/s1';
const PREVIEW = `${PAGE}/manual-publication/preview`;
const PUBLISH = `${PAGE}/manual-publication/publish`;
const KNOWN = 'a'.repeat(128);
const UNKNOWN = 'b'.repeat(128);
const DROPPED = 'c'.repeat(128);

let http: HttpTestingController;
let fixture: ComponentFixture<ServerPageView>;

beforeEach(() => {
  Element.prototype.scrollIntoView = vi.fn();
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])] });
  http = TestBed.inject(HttpTestingController);
});

afterEach(() => {
  vi.useRealTimers();
  fixture.nativeElement.remove();
});

function serverPage(revision: number, extra: Record<string, unknown> = {}, id = 's1', name = 'Survival') {
  const entry = (fileName: string, sha512: string) => ({ fileName, sha512, shortHash: sha512.slice(0, 12), classification: 'BOTH_REQUIRED', modIds: [], modVersion: null, userCreated: null, provider: null, projectUrl: null, autoResolved: false, reviewState: 'APPROVED' });
  return {
    info: { id, name, minecraftVersion: '1.21.1', loader: 'neoforge', loaderVersion: null, inventoryAt: '2026-11-14T10:00:00Z', publishedRevision: revision, inventoryStale: false },
    policy: 'MANUAL',
    entries: [entry('known.jar', KNOWN), entry('private.jar', UNKNOWN)],
    unreviewed: 0,
    pending: 0,
    manifestRevision: revision,
    manifest: [],
    coverage: null,
    history: [],
    curseForgeStatus: 'DISABLED',
    ...extra,
  };
}

const published = { id: 9, scanId: 'scan-2', policy: 'MANUAL', outcome: 'PUBLISHED', revision: 3, detail: 'Published manually (preview preview-1)', actor: 'admin-id', createdAt: '2026-11-14T11:00:00Z' };

function previewOf(extra: Record<string, unknown> = {}) {
  return {
    previewId: 'preview-1',
    serverId: 's1',
    serverName: 'Survival',
    minecraftVersion: '1.21.1',
    loader: 'neoforge',
    loaderVersion: null,
    scanId: 'scan-2',
    currentRevision: 2,
    revision: 3,
    unchanged: false,
    blockers: [],
    files: [
      { fileName: 'known.jar', sha512: KNOWN, classification: 'BOTH_REQUIRED', source: 'MODRINTH', change: 'UNCHANGED' },
      { fileName: 'private.jar', sha512: UNKNOWN, classification: 'SERVER_ONLY', source: 'MANUAL', change: 'ADDED' },
    ],
    removed: [{ fileName: 'dropped.jar', sha512: DROPPED, classification: 'CLIENT_REQUIRED' }],
    ...extra,
  };
}

function root(): HTMLElement {
  return fixture.nativeElement as HTMLElement;
}

function text(element: Element | null | undefined): string {
  return element?.textContent?.replace(/\s+/g, ' ').trim() ?? '';
}

async function settle(): Promise<void> {
  await fixture.whenStable();
  fixture.detectChanges();
}

function find(label: string, within: ParentNode = root()): HTMLButtonElement | undefined {
  return Array.from(within.querySelectorAll('button')).find((b) => text(b) === label);
}

function button(label: string, within: ParentNode = root()): HTMLButtonElement {
  const found = find(label, within);
  if (!found) {
    throw new Error(`No button "${label}"`);
  }
  return found;
}

/** The open preview, or `null`. */
function panel(): HTMLElement | null {
  return root().querySelector<HTMLElement>('section[aria-labelledby="manual-preview-title"]');
}

async function open(extra: Record<string, unknown> = {}): Promise<void> {
  fixture = TestBed.createComponent(ServerPageView);
  document.body.appendChild(root());
  fixture.componentRef.setInput('id', 's1');
  fixture.detectChanges();
  http.expectOne(PAGE).flush(serverPage(2, extra));
  await settle();
}

/** Asks for a preview and leaves the request open. */
function ask(): TestRequest {
  button('Preview manifest').click();
  fixture.detectChanges();
  return http.expectOne(PREVIEW);
}

async function showPreview(extra: Record<string, unknown> = {}): Promise<void> {
  ask().flush(previewOf(extra));
  await settle();
}

/** Confirms the open preview and leaves the request open. */
function confirm(): TestRequest {
  button('Publish revision 3', panel()!).click();
  fixture.detectChanges();
  return http.expectOne(PUBLISH);
}

function expectNoRequests(): void {
  expect(http.match(() => true).map((r) => `${r.request.method} ${r.request.url}`)).toEqual([]);
}

describe('ServerPageView manual publication', () => {
  it('shows the target, every file with its whole hash and what changes, without publishing', async () => {
    await open();
    const request = ask();
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({});
    request.flush(previewOf());
    await settle();

    const shown = text(panel());
    for (const part of ['Survival', '1.21.1', 'neoforge', 'r2', 'scan-2']) {
      expect(shown).toContain(part);
    }
    const rows = Array.from(panel()!.querySelectorAll('table tbody tr')).map(text);
    expect(rows).toHaveLength(3);
    for (const [row, ...parts] of [
      [rows[0], 'known.jar', KNOWN, 'Both required', 'Modrinth', 'Unchanged'],
      [rows[1], 'private.jar', UNKNOWN, 'Server only', 'Manual', 'Added'],
      [rows[2], 'dropped.jar', DROPPED, 'Removed'],
    ]) {
      parts.forEach((part) => expect(row).toContain(part));
    }
    expect(document.activeElement?.id).toBe('manual-preview-title');
    expect(text(document.activeElement)).toBe('Preview of revision 3');
    expectNoRequests();
  });

  it('writes nothing on Cancel and returns focus to the button that opened the preview', async () => {
    await open();
    await showPreview();

    button('Cancel', panel()!).click();
    await settle();

    expect(panel()).toBeNull();
    expect(document.activeElement).toBe(button('Preview manifest'));
    expectNoRequests();
  });

  function escape(target: Element): void {
    target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }));
  }

  it.each([
    ['the heading', {}, () => panel()!.querySelector('h2')!],
    ['Cancel', {}, () => button('Cancel', panel()!)],
    ['a blocked preview', { previewId: null, blockers: [{ fileName: null, reason: 'Duplicate project pins' }] }, () => panel()!.querySelector('h2')!],
  ])('cancels on Escape from %s without writing and returns to the trigger', async (_, extra, target) => {
    await open();
    await showPreview(extra);

    escape(target());
    await settle();

    expect(panel()).toBeNull();
    expect(document.activeElement).toBe(button('Preview manifest'));
    expectNoRequests();
  });

  it('ignores Escape while the publication is pending', async () => {
    await open();
    await showPreview();
    const request = confirm();

    escape(panel()!.querySelector('h2')!);
    escape(panel()!.querySelector('button[aria-busy="true"]')!);
    // No settle here: the fixture is not stable while the publication is open.
    fixture.detectChanges();

    expect(panel()).not.toBeNull();
    expect(request.cancelled).toBe(false);
    expectNoRequests();
  });

  it('keeps the preview on Escape pressed outside it', async () => {
    await open();
    await showPreview();

    escape(button('Re-evaluate now'));
    await settle();

    expect(panel()).not.toBeNull();
    expectNoRequests();
  });

  it('publishes the confirmed preview once however often it is activated, then shows the stored result', async () => {
    await open();
    await showPreview();
    const publish = button('Publish revision 3', panel()!);
    const cancel = button('Cancel', panel()!);

    const request = confirm();
    publish.click();
    publish.click();
    fixture.detectChanges();

    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ previewId: 'preview-1' });
    expect(publish.getAttribute('aria-busy')).toBe('true');
    expect(cancel.disabled, 'a running publication cannot be cancelled').toBe(true);
    expectNoRequests();

    request.flush({ revision: 3 });
    http.expectOne(PAGE).flush(serverPage(3, { history: [published] }));
    await settle();

    expect(panel()).toBeNull();
    expect(text(root().querySelector('.alert-success[role="status"]'))).toBe('Revision 3 published.');
    expect(text(root())).toContain('manifest r3');
    expect(document.activeElement).toBe(button('Preview manifest'));
    button('Publication history').click();
    fixture.detectChanges();
    expect(text(root().querySelector('ul[aria-label="Publication attempts"]'))).toContain('Published');
    expectNoRequests();
  });

  it('sends one preview request while the answer is slow', async () => {
    await open();
    const trigger = button('Preview manifest');
    const request = ask();
    trigger.click();
    fixture.detectChanges();

    expect(trigger.disabled).toBe(true);
    expect(trigger.getAttribute('aria-busy')).toBe('true');
    expectNoRequests();
    request.flush(previewOf());
    await settle();
    expect(panel()).not.toBeNull();
  });

  it('names every blocker and offers nothing to confirm', async () => {
    await open();
    await showPreview({
      previewId: null,
      blockers: [
        { fileName: 'private.jar', reason: 'A mod provider is temporarily unavailable' },
        { fileName: null, reason: 'Duplicate project pins' },
      ],
    });

    const alert = text(panel()?.querySelector('[role="alert"]'));
    for (const part of ['private.jar', 'A mod provider is temporarily unavailable', 'Duplicate project pins']) {
      expect(alert).toContain(part);
    }
    expect(find('Publish revision 3')).toBeUndefined();
    expect(button('Cancel', panel()!).disabled).toBe(false);
    expectNoRequests();
  });

  it('says so when there is nothing new to publish', async () => {
    await open();
    await showPreview({ previewId: null, unchanged: true, removed: [] });

    expect(text(panel())).toContain('Nothing changed since revision 2.');
    expect(find('Publish revision 3')).toBeUndefined();
  });

  it('asks for no preview before an inventory was accepted', async () => {
    const { info } = serverPage(2);
    await open({ info: { ...info, inventoryAt: null }, entries: [] });

    expect(button('Preview manifest').disabled).toBe(true);
  });

  it('reports a failed preview and stays usable', async () => {
    await open();
    ask().flush({ code: 'PROVIDER_UNAVAILABLE', message: 'The provider is temporarily unavailable' }, { status: 503, statusText: 'Unavailable' });
    await settle();

    expect(text(root().querySelector('[role="alert"]'))).toBe('The mod provider is temporarily unavailable. Try again later.');
    expect(panel()).toBeNull();
    expect(button('Preview manifest').disabled).toBe(false);
    expectNoRequests();
  });

  it('drops a refused preview, reloads the page and asks for nothing by itself', async () => {
    await open();
    await showPreview();
    confirm().flush({ code: 'PREVIEW_STALE', message: 'The server changed since the preview. Preview again.' }, { status: 409, statusText: 'Conflict' });
    http.expectOne(PAGE).flush(serverPage(3));
    await settle();

    expect(text(root().querySelector('[role="alert"]'))).toBe('The server changed since the preview. Preview again.');
    expect(root().querySelector('.alert-success')).toBeNull();
    expect(panel()).toBeNull();
    expect(text(root())).toContain('manifest r3');
    expectNoRequests();
  });

  describe('when the outcome of a publication is unknown', () => {
    const lost = [
      ['a lost connection', (request: TestRequest) => request.error(new ProgressEvent('error'))],
      ['a gateway timeout', (request: TestRequest) => request.flush(null, { status: 504, statusText: 'Gateway Timeout' })],
      ['a gateway timeout with a JSON error code', (request: TestRequest) => request.flush({ code: 'GATEWAY_TIMEOUT', message: 'Upstream timed out' }, { status: 504, statusText: 'Gateway Timeout' })],
    ] as const;

    it.each(lost)('reports the revision as published once the server says so after %s', async (_, fail) => {
      await open();
      await showPreview();
      fail(confirm());
      fixture.detectChanges();
      expect(find('Publish revision 3'), 'no second publication before the state is known').toBeUndefined();
      http.expectOne(PAGE).flush(serverPage(3, { history: [published] }));
      await settle();

      expect(text(root().querySelector('.alert-success[role="status"]'))).toContain('Revision 3 is published.');
      expect(root().querySelector('.alert-danger')).toBeNull();
      expectNoRequests();
    });

    it.each(lost)('says that nothing was published when the server still has the old revision after %s', async (_, fail) => {
      await open();
      await showPreview();
      fail(confirm());
      http.expectOne(PAGE).flush(serverPage(2));
      await settle();

      expect(text(root().querySelector('.alert-danger[role="alert"]'))).toContain('Revision 3 is not published.');
      expect(root().querySelector('.alert-success')).toBeNull();
      expect(panel()).toBeNull();
      expectNoRequests();
    });

    it.each([
      ['another preview of the same scan', 'Published manually (preview preview-2)'],
      ['a publication recorded without its preview', 'Published manually'],
      ['a publication recorded without a detail', null],
    ])('claims neither outcome when the history shows %s', async (_, detail) => {
      await open();
      await showPreview();
      confirm().error(new ProgressEvent('error'));
      http.expectOne(PAGE).flush(serverPage(3, { history: [{ ...published, actor: 'other-admin-id', detail }] }));
      await settle();

      expect(text(root().querySelector('.alert-danger[role="alert"]'))).toContain('It is unknown whether revision 3 was published.');
      expect(root().querySelector('.alert-success')).toBeNull();
      expect(panel()).toBeNull();
      expectNoRequests();
    });

    it('claims neither outcome when the state cannot be read either', async () => {
      await open();
      await showPreview();
      confirm().error(new ProgressEvent('error'));
      http.expectOne(PAGE).error(new ProgressEvent('error'));
      await settle();

      expect(text(root().querySelector('.alert-danger[role="alert"]'))).toContain('It is unknown whether revision 3 was published.');
      expect(root().querySelector('.alert-success')).toBeNull();
      expect(panel()).toBeNull();
      expectNoRequests();
    });

    it('checks the state when the server does not answer in time', async () => {
      await open();
      await showPreview();
      vi.useFakeTimers();
      const request = confirm();

      vi.advanceTimersByTime(30_000);
      fixture.detectChanges();

      expect(request.cancelled).toBe(true);
      http.expectOne(PAGE).flush(serverPage(3, { history: [published] }));
      fixture.detectChanges();
      expect(text(root())).toContain('Revision 3 is published.');
      expectNoRequests();
    });
  });

  it('drops an open preview when the page data is replaced', async () => {
    await open();
    await showPreview();

    button('Re-evaluate now').click();
    http.expectOne(`${PAGE}/reevaluate`).flush({});
    http.expectOne(PAGE).flush(serverPage(2));
    await settle();

    expect(panel()).toBeNull();
    expectNoRequests();
  });

  it.each(['pending', 'open'])('carries no %s preview over to another server', async (stage) => {
    await open();
    const request = ask();
    if (stage === 'open') {
      request.flush(previewOf());
      await settle();
      expect(panel()).not.toBeNull();
    }

    fixture.componentRef.setInput('id', 's2');
    fixture.detectChanges();
    expect(request.cancelled, 'the request of the server that was left has ended').toBe(true);
    http.expectOne('/ui/api/servers/s2').flush(serverPage(7, {}, 's2', 'Creative'));
    await settle();

    expect(text(root().querySelector('h1'))).toBe('Creative');
    expect(panel()).toBeNull();
    expect(button('Preview manifest').disabled).toBe(false);
    expectNoRequests();
  });

  it('leads from the classification hint to the preview', async () => {
    await open();
    button('Classify').click();
    await settle();

    const link = Array.from(root().querySelectorAll<HTMLAnchorElement>('#classify-form a')).find((a) => text(a) === 'publish a manifest by hand');
    expect(link).toBeDefined();
    link!.click();
    await settle();

    expect(document.activeElement).toBe(button('Preview manifest'));
    expectNoRequests();
  });
});
