import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter, withComponentInputBinding } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { formatTimestamp } from '../../shared/format/format';
import { ServerPageView } from './server-page';

let http: HttpTestingController;

beforeEach(() => {
  Element.prototype.scrollIntoView = vi.fn();
  const routes = [{ path: 'servers/:id', component: ServerPageView }];
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter(routes, withComponentInputBinding())] });
  http = TestBed.inject(HttpTestingController);
});

function entry(index: number, classification: string | null = 'SERVER_ONLY') {
  const name = `mod-${String(index).padStart(2, '0')}.jar`;
  return { fileName: name, sha512: `sha${index}`, shortHash: `h${index}`, classification };
}

function pageWith(entries: ReturnType<typeof entry>[], manifestSize = 2) {
  return {
    info: { id: 's1', name: 'Survival', minecraftVersion: '1.21', loader: 'fabric', loaderVersion: null, inventoryAt: '2026-11-14', publishedRevision: 2, inventoryStale: false },
    policy: 'MANUAL',
    entries,
    unreviewed: entries.filter((e) => e.classification === null && (e as { reviewState?: string }).reviewState === undefined).length,
    pending: entries.filter((e) => ['PENDING_PROVIDER', 'AWAITING_EVALUATION'].includes((e as { reviewState?: string }).reviewState ?? '')).length,
    manifestRevision: 2,
    manifest: Array.from({ length: manifestSize }, (_, i) => ({ fileName: `m${i}.jar`, projectId: 'p', versionId: 'v', classification: 'CLIENT_REQUIRED' })),
    coverage: null,
    history: [],
  };
}

async function settle(fixture: ComponentFixture<unknown>): Promise<void> {
  await fixture.whenStable();
  fixture.detectChanges();
}

async function open(entries: ReturnType<typeof entry>[], manifestSize = 2): Promise<ComponentFixture<ServerPageView>> {
  const fixture = TestBed.createComponent(ServerPageView);
  fixture.componentRef.setInput('id', 's1');
  fixture.detectChanges();
  http.expectOne('/ui/api/servers/s1').flush(pageWith(entries, manifestSize));
  await settle(fixture);
  return fixture;
}

function root(fixture: ComponentFixture<unknown>): HTMLElement {
  return fixture.nativeElement as HTMLElement;
}

/** File names shown in the "Server mods" table. */
function modRows(fixture: ComponentFixture<unknown>): string[] {
  return Array.from(root(fixture).querySelectorAll('#mods-table tbody td[data-label="File"]')).map((td) => td.textContent?.trim() ?? '');
}

function button(fixture: ComponentFixture<unknown>, label: string): HTMLButtonElement {
  const found = Array.from(root(fixture).querySelectorAll('button')).find((b) => b.textContent?.trim() === label);
  if (!found) {
    throw new Error(`No button "${label}"`);
  }
  return found;
}

function classifyButtons(fixture: ComponentFixture<unknown>): HTMLButtonElement[] {
  return Array.from(root(fixture).querySelectorAll<HTMLButtonElement>('button')).filter((b) => b.textContent?.trim() === 'Classify');
}

function filterBy(fixture: ComponentFixture<unknown>, value: string): void {
  const input = root(fixture).querySelector<HTMLInputElement>('input#mods-filter')!;
  input.value = value;
  input.dispatchEvent(new Event('input'));
}

function toggleNeedsReview(fixture: ComponentFixture<unknown>): void {
  root(fixture).querySelector<HTMLInputElement>('input#mods-needs-review')!.click();
}

function pagerText(fixture: ComponentFixture<unknown>): string {
  return root(fixture).querySelector('nav[aria-label="Pages"]')?.textContent ?? '';
}

const sixty = Array.from({ length: 60 }, (_, i) => entry(i + 1));

describe('ServerPageView mods table', () => {
  it('still lists every entry when nothing is filtered', async () => {
    const fixture = await open([entry(1), entry(2), entry(3)]);

    expect(modRows(fixture)).toEqual(['mod-01.jar', 'mod-02.jar', 'mod-03.jar']);
    expect(root(fixture).querySelector('#mods-table')?.classList.contains('ms-table-stack')).toBe(true);
    expect(root(fixture).querySelector('nav[aria-label="Pages"]')).toBeNull();
  });

  it('filters by file name ignoring case and announces the match count', async () => {
    const fixture = await open([entry(1), { ...entry(2), fileName: 'Sodium-Fabric.jar' }, { ...entry(3), fileName: 'sodium-extra.jar' }]);

    filterBy(fixture, 'SODIUM');
    fixture.detectChanges();

    expect(modRows(fixture)).toEqual(['Sodium-Fabric.jar', 'sodium-extra.jar']);
    const live = root(fixture).querySelector('[role="status"]#mods-count');
    expect(live?.textContent?.trim()).toBe('Showing 2 of 3 mods');
  });

  it('has a labelled search field for the filter', async () => {
    const fixture = await open([entry(1)]);

    const input = root(fixture).querySelector<HTMLInputElement>('input#mods-filter')!;
    expect(input.type).toBe('search');
    expect(input.name).toBe('filter');
    expect(root(fixture).querySelector('label[for="mods-filter"]')?.textContent).toContain('Filter mods');
  });

  it('shows classifications and review state as readable labels', async () => {
    const fixture = await open([entry(1, null), entry(2, 'SERVER_ONLY')]);

    const badges = Array.from(root(fixture).querySelectorAll('#mods-table .badge')).map((b) => b.textContent?.trim());
    expect(badges).toEqual(['Unreviewed', 'Unknown provider', 'Server only', 'Unknown provider']);
    const options = Array.from(root(fixture).querySelectorAll('select option')).map((o) => o.textContent?.trim());
    expect(options).toContain('Trusted auto');
    expect(options).not.toContain('TRUSTED_AUTO');
  });

  it('marks files Modrinth verified and approvals automatic publication recorded', async () => {
    const fixture = await open([{ ...entry(1), provider: 'MODRINTH', autoResolved: true } as ReturnType<typeof entry>]);

    const badges = Array.from(root(fixture).querySelectorAll('#mods-table .badge')).map((b) => b.textContent?.trim());
    expect(badges).toEqual(['Server only', 'Modrinth verified', 'Auto-resolved']);
  });

  it('marks a CurseForge file as a manual download and links its official page', async () => {
    const page = 'https://www.curseforge.com/minecraft/mc-mods/mine/files/1';
    const fixture = await open([{ ...entry(1), provider: 'CURSEFORGE', projectUrl: page } as ReturnType<typeof entry>]);

    const badges = Array.from(root(fixture).querySelectorAll('#mods-table .badge')).map((b) => b.textContent?.trim());
    expect(badges).toEqual(['Server only', 'CurseForge verified', 'Manual download required']);
    const link = root(fixture).querySelector<HTMLAnchorElement>(`#mods-table a[href="${page}"]`)!;
    expect(link.rel).toBe('noopener noreferrer');
    expect(link.getAttribute('aria-label')).toBe('Project page of mod-01.jar');
  });

  it('says which unclassified files wait for automatic classification and keeps them out of Needs review', async () => {
    const waiting = { ...entry(2, null), reviewState: 'PENDING_PROVIDER' } as ReturnType<typeof entry>;
    const evaluating = { ...entry(3, null), reviewState: 'AWAITING_EVALUATION' } as ReturnType<typeof entry>;
    const fixture = await open([entry(1, null), waiting, evaluating]);

    const badges = Array.from(root(fixture).querySelectorAll('#mods-table .badge')).map((b) => b.textContent?.trim());
    expect(badges).toEqual(['Unreviewed', 'Unknown provider', 'Provider unavailable', 'Unknown provider', 'Waiting for automatic classification', 'Unknown provider']);
    expect(root(fixture).textContent?.replace(/\s+/g, ' ')).toContain('1 of 3 need review. 2 waiting for automatic classification.');

    toggleNeedsReview(fixture);
    fixture.detectChanges();

    expect(modRows(fixture)).toEqual(['mod-01.jar']);
  });

  it('shows only unreviewed mods when Needs review is ticked', async () => {
    const fixture = await open([entry(1, null), entry(2), entry(3, null)]);

    toggleNeedsReview(fixture);
    fixture.detectChanges();

    expect(modRows(fixture)).toEqual(['mod-01.jar', 'mod-03.jar']);
    expect(root(fixture).querySelector('#mods-count')?.textContent?.trim()).toBe('Showing 2 of 3 mods');

    toggleNeedsReview(fixture);
    fixture.detectChanges();
    expect(modRows(fixture)).toHaveLength(3);
  });

  it('pages in blocks of 25 and goes back to page 1 when the filter or toggle changes', async () => {
    const fixture = await open(sixty);

    expect(modRows(fixture)).toHaveLength(25);
    expect(modRows(fixture)[0]).toBe('mod-01.jar');
    expect(pagerText(fixture)).toContain('Page 1 of 3');
    expect(button(fixture, 'Previous').disabled).toBe(true);

    button(fixture, 'Next').click();
    fixture.detectChanges();
    expect(modRows(fixture)[0]).toBe('mod-26.jar');
    expect(pagerText(fixture)).toContain('Page 2 of 3');

    filterBy(fixture, 'mod-');
    fixture.detectChanges();
    expect(modRows(fixture)[0]).toBe('mod-01.jar');
    expect(pagerText(fixture)).toContain('Page 1 of 3');

    button(fixture, 'Next').click();
    fixture.detectChanges();
    expect(pagerText(fixture)).toContain('Page 2 of 3');
    toggleNeedsReview(fixture);
    fixture.detectChanges();
    expect(modRows(fixture)).toEqual([]);
    expect(root(fixture).textContent).toContain('No mods match.');
  });

  it('keeps the latest manifest collapsed behind a summary with its rows intact', async () => {
    const fixture = await open([entry(1)], 94);

    const details = root(fixture).querySelector('details')!;
    expect(details.open).toBe(false);
    expect(details.querySelector('summary')?.textContent?.trim()).toBe('Latest manifest (94 artifacts)');
    expect(details.querySelectorAll('table.ms-table-stack tbody tr')).toHaveLength(94);
    expect(details.querySelector('td[data-label="Project"]')).not.toBeNull();
  });
});

describe('ServerPageView classify focus', () => {
  /** Focuses before clicking, as keyboard activation does. */
  async function activate(fixture: ComponentFixture<unknown>, trigger: HTMLElement): Promise<void> {
    trigger.focus();
    trigger.click();
    await settle(fixture);
  }

  async function escape(fixture: ComponentFixture<unknown>, selector: string): Promise<void> {
    root(fixture).querySelector(selector)!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }));
    await settle(fixture);
  }

  it('opens a labelled form and focuses the classification field', async () => {
    const fixture = await open([entry(1, null)]);

    button(fixture, 'Classify').click();
    await settle(fixture);

    expect(root(fixture).querySelector('#classify-form label')?.textContent).toContain('Classification');
    expect(document.activeElement?.getAttribute('formcontrolname')).toBe('classification');
    expect(root(fixture).querySelector('input[formcontrolname="reason"]')).not.toBeNull();
  });

  it.each(['#classification', '#reason'])('closes on Escape from %s, returns to that row and writes nothing', async (selector) => {
    const fixture = await open([entry(1), entry(2), entry(3)]);
    await activate(fixture, classifyButtons(fixture)[1]);

    await escape(fixture, selector);

    expect(root(fixture).querySelector('#classify-form')).toBeNull();
    expect(document.activeElement).toBe(classifyButtons(fixture)[1]);
    expect(http.match(() => true)).toEqual([]);
  });

  it('focuses the first field of another row and returns to its trigger, not the earlier one', async () => {
    const fixture = await open([entry(1), entry(2), entry(3)]);
    await activate(fixture, classifyButtons(fixture)[0]);
    await activate(fixture, classifyButtons(fixture)[2]);
    expect(document.activeElement?.id).toBe('classification');

    await escape(fixture, '#classification');

    expect(document.activeElement).toBe(classifyButtons(fixture)[2]);
  });

  it('ignores Escape pressed outside the form', async () => {
    const fixture = await open([entry(1)]);
    await activate(fixture, classifyButtons(fixture)[0]);

    await escape(fixture, '#mods-filter');

    expect(root(fixture).querySelector('#classify-form')).not.toBeNull();
  });

  it('returns focus to the Classify button of the row after Cancel', async () => {
    const fixture = await open([entry(1), entry(2), entry(3)]);
    document.body.appendChild(root(fixture));

    classifyButtons(fixture)[1].click();
    await settle(fixture);
    button(fixture, 'Cancel').click();
    await settle(fixture);

    expect(document.activeElement?.tagName).toBe('BUTTON');
    expect(document.activeElement?.getAttribute('data-sha')).toBe('sha2');
  });

  it('returns focus to the Classify button after a successful Approve', async () => {
    const entries = [entry(1), entry(2)];
    const fixture = await open(entries);
    document.body.appendChild(root(fixture));
    classifyButtons(fixture)[1].click();
    await settle(fixture);
    const reason = root(fixture).querySelector<HTMLInputElement>('input[formcontrolname="reason"]')!;
    reason.value = 'checked';
    reason.dispatchEvent(new Event('input'));

    button(fixture, 'Approve').click();
    http.expectOne('/ui/api/servers/s1/classification').flush({});
    http.expectOne('/ui/api/servers/s1').flush(pageWith(entries));
    await settle(fixture);

    expect(document.activeElement?.getAttribute('data-sha')).toBe('sha2');
  });
});

describe('ServerPageView loading', () => {
  it('shows an announced skeleton placeholder while the server loads', () => {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();

    expect(root(fixture).querySelector('[role="status"]')?.textContent).toContain('Loading server…');
    expect(root(fixture).querySelector('.placeholder-glow')).not.toBeNull();
    http.expectOne('/ui/api/servers/s1');
  });
});

describe('ServerPageView temporary failure', () => {
  const attempt = (id: number, outcome: string, revision = 2) => ({ id, scanId: 's', policy: 'TRUSTED_AUTO', outcome, revision, detail: 'd', actor: 'system', createdAt: '2026-12-05T00:00:00Z' });

  async function openWith(history: unknown[]): Promise<string> {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    http.expectOne('/ui/api/servers/s1').flush({ ...pageWith([entry(1)]), history });
    await settle(fixture);
    return root(fixture).textContent ?? '';
  }

  it('says so when the newest attempt could not reach Modrinth', async () => {
    expect(await openWith([attempt(2, 'TEMPORARILY_UNAVAILABLE'), attempt(1, 'PUBLISHED')])).toContain('Temporary failure');
  });

  it('says nothing once a manifest was published after the failed attempt', async () => {
    expect(await openWith([attempt(1, 'TEMPORARILY_UNAVAILABLE', 1)])).not.toContain('Temporary failure');
  });

  it('says nothing once a later attempt succeeded', async () => {
    expect(await openWith([attempt(2, 'PUBLISHED'), attempt(1, 'TEMPORARILY_UNAVAILABLE')])).not.toContain('Temporary failure');
  });
});

describe('ServerPageView classify hint', () => {
  async function formText(extra: Record<string, unknown>): Promise<string> {
    const fixture = await open([{ ...entry(1, null), modIds: ['sethome'], provider: null, userCreated: null, ...extra } as ReturnType<typeof entry>]);
    button(fixture, 'Classify').click();
    await settle(fixture);
    return root(fixture).querySelector('#classify-form')?.textContent ?? '';
  }

  it('warns that classifying alone does not publish a file no provider knows', async () => {
    const text = await formText({});

    expect(text).toContain('Classifying alone does not publish a file no provider knows');
    expect(text).toContain('Mark as mine');
  });

  it('suggests only manual publication when the jar declares no mod id', async () => {
    const text = await formText({ modIds: [] });

    expect(text).toContain('publish a manifest by hand');
    expect(text).not.toContain('Mark as mine');
  });

  it('says nothing for a file a provider already verified', async () => {
    expect(await formText({ provider: 'CURSEFORGE' })).not.toContain('Classifying alone');
  });

  it('says nothing for a registered user-created file', async () => {
    expect(await formText({ userCreated: { registrationId: 1, global: false, status: 'CLASSIFICATION_REQUIRED' } })).not.toContain('Classifying alone');
  });
});

describe('ServerPageView project suggestions', () => {
  const unknown = (index: number) => ({ ...entry(index, null), modIds: ['mine'], provider: null, userCreated: null }) as ReturnType<typeof entry>;
  const candidate = { slug: 'mine', title: 'Mine', description: 'A mod', url: 'https://modrinth.com/mod/mine', matchesModId: true, exactFile: false, provider: 'MODRINTH' };
  const url = '/ui/api/servers/s1/entries/sha1/suggestions';

  async function search(advisorEnabled: boolean): Promise<ComponentFixture<ServerPageView>> {
    const fixture = await open([unknown(1), unknown(2)]);
    button(fixture, 'Classify').click();
    await settle(fixture);
    button(fixture, 'Find project').click();
    http.expectOne(url).flush({ candidates: [candidate], advisorEnabled });
    await settle(fixture);
    return fixture;
  }

  const form = (fixture: ComponentFixture<unknown>) => root(fixture).querySelector('#classify-form')?.textContent ?? '';

  it('lists likely projects and asks Claude only when told to', async () => {
    const fixture = await search(true);

    expect(form(fixture)).toContain('Matches mod id');
    expect(form(fixture)).toContain('do not identify or publish');
    expect(root(fixture).querySelector('#classify-form a[href="https://modrinth.com/mod/mine"]')).not.toBeNull();
    http.expectNone(`${url}/advice`);

    button(fixture, 'Ask Claude').click();
    const request = http.expectOne(`${url}/advice`);
    expect(request.request.method).toBe('POST');
    request.flush({ slug: 'mine', reason: 'Same mod id' });
    await settle(fixture);

    expect(form(fixture)).toContain("Claude's pick");
    expect(form(fixture)).toContain('Same mod id');
  });

  it('names a pick that is not in the listed projects', async () => {
    const fixture = await search(true);
    button(fixture, 'Ask Claude').click();
    http.expectOne(`${url}/advice`).flush({ slug: 'newer', reason: 'Closer match' });
    await settle(fixture);

    expect(form(fixture)).toContain("Claude's pick: newer");
    expect(root(fixture).querySelector('#classify-form a[href="https://modrinth.com/mod/newer"]')).not.toBeNull();
  });

  it('names the provider of each candidate and links a CurseForge pick to CurseForge', async () => {
    const fixture = await search(true);
    expect(form(fixture)).toContain('Modrinth');
    button(fixture, 'Ask Claude').click();
    http.expectOne(`${url}/advice`).flush({ slug: 'curseforge:other', reason: 'Closer match' });
    await settle(fixture);

    expect(root(fixture).querySelector('#classify-form a[href="https://www.curseforge.com/minecraft/mc-mods/other"]')).not.toBeNull();
  });

  it('says when Modrinth knows the exact file and offers no Claude', async () => {
    const fixture = await open([unknown(1), unknown(2)]);
    button(fixture, 'Classify').click();
    await settle(fixture);
    button(fixture, 'Find project').click();
    http.expectOne(url).flush({ candidates: [{ ...candidate, matchesModId: false, exactFile: true }], advisorEnabled: true });
    await settle(fixture);

    expect(form(fixture)).toContain('Exact file on Modrinth');
    expect(form(fixture)).toContain('Modrinth knows this exact file');
    expect(form(fixture)).not.toContain('These are hints');
    expect(form(fixture)).not.toContain('Ask Claude');
  });

  it('offers no Claude button when the advisor is off', async () => {
    const fixture = await search(false);

    expect(form(fixture)).not.toContain('Ask Claude');
  });

  it('shows why a request was refused', async () => {
    const fixture = await search(true);
    button(fixture, 'Ask Claude').click();
    http.expectOne(`${url}/advice`).flush({ code: 'ADVISOR_LIMIT', message: 'The daily limit is used up' }, { status: 429, statusText: 'Too Many Requests' });
    await settle(fixture);

    expect(form(fixture)).toContain('The daily limit is used up');
  });

  it('forgets the results when another file is classified', async () => {
    const fixture = await search(false);
    Array.from(root(fixture).querySelectorAll<HTMLButtonElement>('button[data-sha="sha2"]'))[0].click();
    await settle(fixture);

    expect(form(fixture)).not.toContain('Matches mod id');
  });

  it('offers no search for a file Modrinth already verified', async () => {
    const fixture = await open([{ ...unknown(1), provider: 'MODRINTH' } as ReturnType<typeof entry>]);
    button(fixture, 'Classify').click();
    await settle(fixture);

    expect(form(fixture)).not.toContain('Find project');
  });
});

describe('ServerPageView providers', () => {
  async function openPage(extra: Record<string, unknown>): Promise<HTMLElement> {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    http.expectOne('/ui/api/servers/s1').flush({ ...pageWith([entry(1)]), ...extra });
    await settle(fixture);
    return root(fixture);
  }

  it.each([
    ['DISABLED', 'CurseForge is disabled'],
    ['UNAUTHORIZED', 'CurseForge rejected the API key'],
    ['RATE_LIMITED', 'rate limit'],
    ['UNAVAILABLE', 'CurseForge is unavailable right now'],
  ])('explains CurseForge status %s', async (curseForgeStatus, notice) => {
    expect((await openPage({ curseForgeStatus })).textContent).toContain(notice);
  });

  it('names the CurseForge rate limit and says to wait, without calling it an outage', async () => {
    const notice = (await openPage({ curseForgeStatus: 'RATE_LIMITED' })).querySelector('#curseforge-status')?.textContent ?? '';

    expect(notice).toContain('CurseForge');
    expect(notice).toMatch(/rate limit/i);
    expect(notice).toMatch(/wait/i);
    expect(notice).not.toContain('unavailable right now');
  });

  it('gives a next step for a CurseForge outage', async () => {
    const notice = (await openPage({ curseForgeStatus: 'UNAVAILABLE' })).querySelector('#curseforge-status')?.textContent ?? '';

    expect(notice).toContain('CurseForge is unavailable right now.');
    expect(notice).toContain('Modrinth keeps working.');
    expect(notice).toMatch(/try again|retry|retried|reload|re-evaluate|check (back|again)/i);
    expect(notice).not.toMatch(/rate limit/i);
  });

  it('says nothing about a working CurseForge', async () => {
    const page = await openPage({ curseForgeStatus: 'OK' });

    expect(page.querySelector('#curseforge-status')).toBeNull();
  });

  it('marks manual downloads in the manifest and links the project', async () => {
    const link = 'https://www.curseforge.com/minecraft/mc-mods/mine/files/1';
    const row = { fileName: 'c.jar', projectId: 'curseforge:1', versionId: 'curseforge:2', classification: 'CLIENT_REQUIRED', provider: 'CURSEFORGE', projectUrl: link, manualDownload: true };
    const page = await openPage({ manifest: [row] });

    const manifest = page.querySelector('section[aria-labelledby="manifest"]')!;
    expect(manifest.textContent).toContain('Manual download required');
    expect(manifest.querySelector(`a[href="${link}"]`)?.textContent?.trim()).toBe('curseforge:1');
  });
});

describe('ServerPageView publication history', () => {
  const url = '/ui/api/servers/s1';

  /** `count` attempts, newest first as the server sends them; each has its own time and detail. */
  function attempts(count: number, label = 'file') {
    return Array.from({ length: count }, (_, i) => ({
      id: count - i,
      scanId: `scan-${count - i}`,
      policy: 'TRUSTED_AUTO',
      outcome: 'REVIEW_REQUIRED',
      revision: null,
      detail: `Needs review: ${label}-${i}-a.jar,  ${label}-${i}-b.jar`,
      actor: 'system',
      createdAt: new Date(Date.UTC(2026, 10, 14) - i * 3_600_000).toISOString(),
    }));
  }

  function files(count: number) {
    return Array.from({ length: count }, (_, i) => entry(i + 1));
  }

  async function show(history: ReturnType<typeof attempts>, entries = files(1)): Promise<ComponentFixture<ServerPageView>> {
    const fixture = TestBed.createComponent(ServerPageView);
    document.body.appendChild(root(fixture));
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    http.expectOne(url).flush({ ...pageWith(entries), history });
    await settle(fixture);
    return fixture;
  }

  function text(element: Element | null | undefined): string {
    return element?.textContent?.replace(/\s+/g, ' ').trim() ?? '';
  }

  function publication(fixture: ComponentFixture<unknown>): HTMLElement {
    return root(fixture).querySelector<HTMLElement>('section[aria-labelledby="publication"]')!;
  }

  function findDisclosure(fixture: ComponentFixture<unknown>): HTMLButtonElement | undefined {
    return Array.from(publication(fixture).querySelectorAll<HTMLButtonElement>('button[aria-expanded]')).find((b) => text(b).startsWith('Publication history'));
  }

  function disclosure(fixture: ComponentFixture<unknown>): HTMLButtonElement {
    const found = findDisclosure(fixture);
    if (!found) {
      throw new Error('No "Publication history" disclosure button');
    }
    return found;
  }

  function rows(fixture: ComponentFixture<unknown>): HTMLButtonElement[] {
    return Array.from(root(fixture).querySelectorAll<HTMLButtonElement>('ul[aria-label="Publication attempts"] > li button[aria-expanded]'));
  }

  function link(fixture: ComponentFixture<unknown>, label: string): HTMLAnchorElement | undefined {
    return Array.from(root(fixture).querySelectorAll('a')).find((a) => text(a) === label);
  }

  function unavailable(control: HTMLButtonElement): boolean {
    return control.disabled || control.getAttribute('aria-disabled') === 'true';
  }

  async function click(fixture: ComponentFixture<unknown>, control: HTMLElement): Promise<void> {
    control.focus();
    control.click();
    fixture.detectChanges();
    await settle(fixture);
  }

  it('puts the mods before publication and coverage', async () => {
    const fixture = await show(attempts(1));

    const order = Array.from(root(fixture).querySelectorAll('section')).map((s) => s.getAttribute('aria-labelledby'));
    expect(order.filter((id) => ['mods', 'publication', 'coverage', 'manifest'].includes(id ?? ''))).toEqual(['mods', 'publication', 'coverage', 'manifest']);
  });

  it.each([0, 1, 30, 300])('lists at most one page of %i mods and jumps to them', async (count) => {
    const fixture = await show(attempts(100), files(count));

    expect(modRows(fixture)).toHaveLength(Math.min(count, 25));
    expect(text(root(fixture))).toContain(`0 of ${count} need review.`);
    const jump = link(fixture, 'Jump to mods');
    expect(jump).toBeDefined();
    await click(fixture, jump!);
    expect(document.activeElement?.id).toBe('mods');
    expect(http.match(() => true)).toEqual([]);
  });

  it('reaches the history from a link at the top', async () => {
    const fixture = await show(attempts(1));

    const jump = link(fixture, 'Jump to publication history');
    expect(jump).toBeDefined();
    await click(fixture, jump!);
    expect(document.activeElement).toBe(disclosure(fixture));
  });

  it('says there is no history instead of offering an empty list', async () => {
    const fixture = await show([]);

    expect(text(publication(fixture))).toContain('No publication history yet.');
    expect(findDisclosure(fixture)).toBeUndefined();
    expect(link(fixture, 'Jump to publication history')).toBeUndefined();
  });

  it.each([1, 5, 6, 100])('keeps %i attempts out of the page until opened, then shows five at a time', async (count) => {
    const history = attempts(count);
    const fixture = await show(history);

    expect(disclosure(fixture).getAttribute('aria-expanded')).toBe('false');
    expect(rows(fixture)).toHaveLength(0);
    expect(root(fixture).textContent).not.toContain('Needs review: file-');

    await click(fixture, disclosure(fixture));

    expect(disclosure(fixture).getAttribute('aria-expanded')).toBe('true');
    const shown = rows(fixture).map(text);
    expect(shown).toHaveLength(Math.min(count, 5));
    shown.forEach((label, i) => {
      expect(label).toContain('Review required');
      expect(label).toContain(formatTimestamp(history[i].createdAt).replace(/\s+/g, ' '));
    });
    expect(root(fixture).querySelector('nav[aria-label="Publication history pages"]') !== null).toBe(count > 5);

    await click(fixture, disclosure(fixture));
    expect(rows(fixture)).toHaveLength(0);
  });

  it('walks to the oldest attempt and back', async () => {
    const fixture = await show(attempts(6));
    await click(fixture, disclosure(fixture));
    const first = rows(fixture).map(text);

    expect(unavailable(button(fixture, 'Newer'))).toBe(true);
    await click(fixture, button(fixture, 'Older'));
    expect(rows(fixture)).toHaveLength(1);
    expect(first).not.toContain(text(rows(fixture)[0]));
    expect(unavailable(button(fixture, 'Older'))).toBe(true);

    await click(fixture, button(fixture, 'Newer'));
    expect(rows(fixture).map(text)).toEqual(first);
  });

  it('shows the exact detail and metadata on request and returns focus on close', async () => {
    const detail = `Needs review: a.jar,  b.jar <b>${'x'.repeat(400)}</b>.jar (shadow)`;
    const fixture = await show([{ ...attempts(1)[0], detail, actor: 'someone' }]);
    await click(fixture, disclosure(fixture));
    await click(fixture, rows(fixture)[0]);

    expect(rows(fixture)[0].getAttribute('aria-expanded')).toBe('true');
    const panel = document.getElementById(rows(fixture)[0].getAttribute('aria-controls') ?? '')!;
    expect(Array.from(panel.querySelectorAll('*')).map((e) => e.textContent)).toContain(detail);
    expect(text(panel)).toContain('someone');
    expect(text(panel)).toContain('Revision');

    await click(fixture, button(fixture, 'Close details'));
    expect(rows(fixture)[0].getAttribute('aria-expanded')).toBe('false');
    expect(document.activeElement).toBe(rows(fixture)[0]);
    expect(root(fixture).textContent).not.toContain(detail);
    expect(http.match(() => true)).toEqual([]);
  });

  it('shows fresh history, closed and at the newest attempt, after a refresh', async () => {
    const fixture = await show(attempts(100, 'old'));
    await click(fixture, disclosure(fixture));
    await click(fixture, button(fixture, 'Older'));
    await click(fixture, rows(fixture)[0]);

    button(fixture, 'Re-evaluate now').click();
    http.expectOne(`${url}/reevaluate`).flush({});
    http.expectOne(url).flush({ ...pageWith(files(1)), history: attempts(6, 'new') });
    await settle(fixture);

    expect(disclosure(fixture).getAttribute('aria-expanded')).toBe('false');
    await click(fixture, disclosure(fixture));
    expect(rows(fixture)).toHaveLength(5);
    await click(fixture, rows(fixture)[0]);
    expect(root(fixture).textContent).toContain('new-0-a.jar');
    expect(root(fixture).textContent).not.toContain('old-');
  });

  it('keeps the page and reports the error when a refresh fails', async () => {
    const fixture = await show(attempts(6));

    button(fixture, 'Re-evaluate now').click();
    http.expectOne(`${url}/reevaluate`).flush({});
    http.expectOne(url).flush(null, { status: 500, statusText: 'Error' });
    await settle(fixture);

    expect(text(root(fixture).querySelector('[role="alert"]'))).toBe('Something went wrong. Try again.');
    expect(modRows(fixture)).toEqual(['mod-01.jar']);
  });

  it('loads the other server with its own data and none of the earlier view state', async () => {
    const fixture = await show(attempts(100, 'first'), files(60));
    await click(fixture, disclosure(fixture));
    await click(fixture, rows(fixture)[0]);
    filterBy(fixture, 'mod-0');
    fixture.detectChanges();
    await click(fixture, classifyButtons(fixture)[0]);

    fixture.componentRef.setInput('id', 's2');
    fixture.detectChanges();
    // No settle here: the fixture is not stable while this request is open.
    const request = http.expectOne('/ui/api/servers/s2');
    fixture.detectChanges();
    expect(text(root(fixture))).toContain('Loading server…');
    expect(modRows(fixture)).toEqual([]);

    const page = pageWith([entry(77)]);
    request.flush({ ...page, info: { ...page.info, id: 's2', name: 'Creative' }, history: attempts(1, 'second') });
    await settle(fixture);

    expect(text(root(fixture).querySelector('h1'))).toBe('Creative');
    expect(modRows(fixture)).toEqual(['mod-77.jar']);
    expect(root(fixture).querySelector<HTMLInputElement>('#mods-filter')?.value).toBe('');
    expect(root(fixture).querySelector('#classify-form')).toBeNull();
    expect(disclosure(fixture).getAttribute('aria-expanded')).toBe('false');
    await click(fixture, disclosure(fixture));
    await click(fixture, rows(fixture)[0]);
    expect(root(fixture).textContent).toContain('second-0-a.jar');
    expect(root(fixture).textContent).not.toContain('first-');
  });

  it('drops a pending re-evaluation and its feedback when the server changes', async () => {
    const fixture = await show(attempts(1));
    button(fixture, 'Re-evaluate now').click();
    fixture.detectChanges();
    const command = http.expectOne(`${url}/reevaluate`);
    expect(root(fixture).querySelector('button[aria-busy="true"]')).not.toBeNull();

    fixture.componentRef.setInput('id', 's2');
    fixture.detectChanges();
    expect(command.cancelled).toBe(true);
    const page = pageWith([entry(77)]);
    http.expectOne('/ui/api/servers/s2').flush({ ...page, info: { ...page.info, id: 's2', name: 'Creative' } });
    await settle(fixture);

    expect(text(root(fixture).querySelector('h1'))).toBe('Creative');
    expect(root(fixture).querySelector('button[aria-busy="true"]')).toBeNull();
    expect(button(fixture, 'Re-evaluate now').disabled).toBe(false);
    expect(root(fixture).textContent).not.toContain('Re-evaluation requested.');
    expect(root(fixture).querySelector('.alert')).toBeNull();
    expect(http.match(() => true)).toEqual([]);
  });

  it('cancels the page request when the view is destroyed', () => {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    const request = http.expectOne(url);

    fixture.destroy();

    expect(request.cancelled).toBe(true);
  });

  it('ignores a late answer for the server that was left', async () => {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    const late = http.expectOne(url);
    fixture.componentRef.setInput('id', 's2');
    fixture.detectChanges();
    const page = pageWith([entry(77)]);
    http.expectOne('/ui/api/servers/s2').flush({ ...page, info: { ...page.info, id: 's2', name: 'Creative' } });
    if (!late.cancelled) {
      late.flush(pageWith([entry(1)]));
    }
    await settle(fixture);

    expect(text(root(fixture).querySelector('h1'))).toBe('Creative');
    expect(modRows(fixture)).toEqual(['mod-77.jar']);
  });
});

describe('ServerPageView initial load failure', () => {
  const url = '/ui/api/servers/s1';

  function start(): ComponentFixture<ServerPageView> {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    return fixture;
  }

  const alertText = (fixture: ComponentFixture<unknown>) => root(fixture).querySelector('[role="alert"]')?.textContent ?? '';
  const heading = (fixture: ComponentFixture<unknown>) => root(fixture).querySelector('h1')?.textContent ?? '';

  it.each([404, 409, 502, 503])('keeps a heading and says what happened and what to do after %i', async (status) => {
    const fixture = start();
    http.expectOne(url).flush(null, { status, statusText: 'Error' });
    await settle(fixture);

    expect(heading(fixture)).toMatch(/server/i);
    expect(alertText(fixture)).toMatch(/server/i);
    expect(alertText(fixture)).toMatch(/retry|try again|server list/i);
    expect(root(fixture).textContent).not.toContain('Loading server…');
    expect(button(fixture, 'Retry').type).toBe('button');
  });

  it('treats an empty server message as none instead of loading for ever', async () => {
    const fixture = start();
    http.expectOne(url).flush({ message: '' }, { status: 503, statusText: 'Unavailable' });
    await settle(fixture);

    expect(heading(fixture)).toMatch(/server/i);
    expect(alertText(fixture)).toMatch(/temporarily unavailable/i);
    expect(root(fixture).textContent).not.toContain('Loading server…');
    expect(button(fixture, 'Retry').type).toBe('button');
  });

  it('keeps the message of an unknown code', async () => {
    const fixture = start();
    http.expectOne(url).flush({ code: 'SOMETHING_NEW', message: 'The database is busy.' }, { status: 503, statusText: 'Unavailable' });
    await settle(fixture);

    expect(alertText(fixture)).toContain('The database is busy.');
  });

  it('reads the server again on Retry and shows it', async () => {
    const fixture = start();
    http.expectOne(url).flush(null, { status: 503, statusText: 'Unavailable' });
    await settle(fixture);

    button(fixture, 'Retry').click();
    const retry = http.expectOne(url);
    fixture.detectChanges();
    expect(retry.request.method).toBe('GET');
    expect(root(fixture).querySelector('[role="alert"]')).toBeNull();
    expect(root(fixture).textContent).toContain('Loading server…');

    retry.flush(pageWith([entry(1)]));
    await settle(fixture);

    expect(heading(fixture).trim()).toBe('Survival');
    expect(modRows(fixture)).toEqual(['mod-01.jar']);
    expect(root(fixture).querySelector('[role="alert"]')).toBeNull();
    expect(() => button(fixture, 'Retry')).toThrow();
    expect(http.match(() => true)).toEqual([]);
  });

  it('allows another retry after a second failure without repeating writes', async () => {
    const fixture = start();
    http.expectOne(url).flush(null, { status: 503, statusText: 'Unavailable' });
    await settle(fixture);

    button(fixture, 'Retry').click();
    http.expectOne(url).flush(null, { status: 404, statusText: 'Missing' });
    await settle(fixture);
    expect(alertText(fixture)).toContain('not found');

    button(fixture, 'Retry').click();
    http.expectOne(url).flush(pageWith([entry(2)]));
    await settle(fixture);

    expect(modRows(fixture)).toEqual(['mod-02.jar']);
    expect(root(fixture).querySelector('[role="alert"]')).toBeNull();
    http.verify();
  });

  it('clears a failed first read when moving to a different server', async () => {
    const fixture = start();
    http.expectOne(url).flush(null, { status: 503, statusText: 'Unavailable' });
    await settle(fixture);

    fixture.componentRef.setInput('id', 's2');
    fixture.detectChanges();
    expect(root(fixture).querySelector('[role="alert"]')).toBeNull();
    const page = pageWith([entry(3)]);
    http.expectOne('/ui/api/servers/s2').flush({ ...page, info: { ...page.info, id: 's2', name: 'Other' } });
    await settle(fixture);

    expect(heading(fixture)).toContain('Other');
    expect(modRows(fixture)).toEqual(['mod-03.jar']);
    http.verify();
  });
});

describe('ServerPageView setup guidance', () => {
  const url = '/ui/api/servers/s1';
  const guide = (fixture: ComponentFixture<unknown>) => root(fixture).querySelector<HTMLAnchorElement>('a[href^="https://github.com/athegreat90/minecraft-modsync/blob/main/"]');

  async function openInventory(inventoryAt: string | null): Promise<ComponentFixture<ServerPageView>> {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    const page = pageWith([], 0);
    http.expectOne(url).flush({ ...page, info: { ...page.info, inventoryAt } });
    await settle(fixture);
    return fixture;
  }

  it('gives the setup step and its guide until the first inventory arrives', async () => {
    const fixture = await openInventory(null);

    expect(root(fixture).textContent).toMatch(/scanner agent/i);
    expect(guide(fixture)).not.toBeNull();

    button(fixture, 'Save').click();
    http.expectOne(`${url}/publication-policy`).flush({});
    http.expectOne(url).flush(pageWith([entry(1)]));
    await settle(fixture);

    expect(root(fixture).textContent).not.toMatch(/scanner agent/i);
    expect(guide(fixture)).toBeNull();
  });

  it('gives no setup step for an inventory without files', async () => {
    const fixture = await openInventory('2026-11-14T10:00:00Z');

    expect(root(fixture).textContent).not.toMatch(/scanner agent/i);
    expect(guide(fixture)).toBeNull();
  });
});

describe('ServerPageView provider failures', () => {
  it.each([
    ['PROVIDER_NOT_FOUND', 502, 'Unknown provider project', /not (be )?(found|known)|unknown|no longer/i, /check|choose|classify|remove|verify/i],
    ['PROVIDER_RATE_LIMITED', 429, 'Provider rate limit reached', /rate limit/i, /wait/i],
    ['PROVIDER_TIMEOUT', 504, 'The provider did not answer in time', /in time|too long|timed? ?out/i, /try again|retry/i],
    // The suggestion search has its own codes; their messages already carry cause and action.
    ['MODRINTH_UNAVAILABLE', 503, 'Modrinth is temporarily unavailable; try again later', /unavailable/i, /try again/i],
  ])('names the file, cause and next action when Find project fails with %s', async (code, status, message, cause, action) => {
    const fixture = await open([entry(1, null)]);
    button(fixture, 'Classify').click();
    await settle(fixture);
    button(fixture, 'Find project').click();
    http.expectOne('/ui/api/servers/s1/entries/sha1/suggestions').flush({ code, message }, { status, statusText: 'Error' });
    await settle(fixture);

    const alert = root(fixture).querySelector('#classify-form [role="alert"]')?.textContent ?? '';
    expect(alert).toContain('mod-01.jar');
    expect(alert).toMatch(/provider|Modrinth/i);
    expect(alert).toMatch(cause);
    expect(alert).toMatch(action);
  });

  // The attempt was recorded under the other policy: only the server's current policy decides what happens next.
  it.each([
    ['MANUAL', 'TRUSTED_AUTO', /Preview manifest again when the provider recovers/i, /automatic|retry|retried|Re-evaluate/i],
    ['TRUSTED_AUTO', 'MANUAL', /Automatic publication will be retried.*Re-evaluate now/i, /Preview manifest/i],
  ])('says what happens next after a temporary publication failure under the %s policy', async (policy, attemptPolicy, next, absent) => {
    const fixture = TestBed.createComponent(ServerPageView);
    fixture.componentRef.setInput('id', 's1');
    fixture.detectChanges();
    const history = [{ id: 1, scanId: 's', policy: attemptPolicy, outcome: 'TEMPORARILY_UNAVAILABLE', revision: 2, detail: 'd', actor: 'system', createdAt: '2026-12-05T00:00:00Z' }];
    http.expectOne('/ui/api/servers/s1').flush({ ...pageWith([entry(1)]), policy, history });
    await settle(fixture);

    const badge = Array.from(root(fixture).querySelectorAll('.badge')).find((b) => b.textContent?.trim() === 'Temporary failure');
    const notice = badge?.parentElement?.textContent ?? '';
    expect(notice).toMatch(/provider was unavailable/i);
    expect(notice).toMatch(next);
    expect(notice).not.toMatch(absent);
  });
});

describe('ServerPageView inventory sort, filters and URL state', () => {
  /**
   * 300 files in an inventory order that is not name order. Everything follows from the number `k` in the name:
   * `k % 4` gives Modrinth, CurseForge, unknown, user-created; `k % 5` gives server only, client required,
   * unreviewed, provider unavailable, waiting for classification.
   */
  const inventory = Array.from({ length: 300 }, (_, i) => {
    const k = (i * 7) % 300;
    return {
      fileName: `mod-${String(k).padStart(3, '0')}.jar`,
      sha512: `sha-${k}`,
      shortHash: `h${k}`,
      modIds: [],
      classification: ['SERVER_ONLY', 'CLIENT_REQUIRED', null, null, null][k % 5],
      reviewState: ['APPROVED', 'APPROVED', 'NEEDS_REVIEW', 'PENDING_PROVIDER', 'AWAITING_EVALUATION'][k % 5],
      provider: ['MODRINTH', 'CURSEFORGE', null, null][k % 4],
      userCreated: k % 4 === 3 ? { registrationId: k, global: false, status: 'EXCLUDED' } : null,
    };
  });

  const names = (...numbers: number[]) => numbers.map((k) => `mod-${String(k).padStart(3, '0')}.jar`);
  /** `count` numbers starting at `from`, `step` apart. */
  const series = (from: number, step: number, count: number) => Array.from({ length: count }, (_, i) => from + i * step);

  async function serve(harness: RouterTestingHarness, id: string): Promise<void> {
    const page = pageWith(inventory as unknown as ReturnType<typeof entry>[]);
    http.expectOne(`/ui/api/servers/${id}`).flush({ ...page, info: { ...page.info, id } });
    await settle(harness.fixture);
  }

  async function visit(address: string): Promise<RouterTestingHarness> {
    const harness = await RouterTestingHarness.create();
    await TestBed.inject(Router).navigateByUrl(address);
    harness.detectChanges();
    await serve(harness, address.split('?')[0].split('/')[2]);
    return harness;
  }

  async function goTo(harness: RouterTestingHarness, address: string): Promise<void> {
    await TestBed.inject(Router).navigateByUrl(address);
    harness.detectChanges();
    await settle(harness.fixture);
  }

  function query(): Record<string, string> {
    return Object.fromEntries(new URL(TestBed.inject(Router).url, 'http://localhost').searchParams);
  }

  function control<T extends HTMLElement = HTMLSelectElement>(harness: RouterTestingHarness, id: string): T {
    const found = root(harness.fixture).querySelector<T>(`#${id}`);
    expect(found, `control #${id}`).not.toBeNull();
    return found!;
  }

  async function choose(harness: RouterTestingHarness, id: string, value: string): Promise<void> {
    const select = control(harness, id);
    select.value = value;
    expect(select.value, `option "${value}" of #${id}`).toBe(value);
    select.dispatchEvent(new Event('change'));
    await settle(harness.fixture);
  }

  async function press(harness: RouterTestingHarness, label: string): Promise<void> {
    button(harness.fixture, label).click();
    await settle(harness.fixture);
  }

  const rows = (harness: RouterTestingHarness) => modRows(harness.fixture);
  const count = (harness: RouterTestingHarness) => control<HTMLElement>(harness, 'mods-count').textContent?.trim();

  it('labels the controls and keeps the inventory order until a sort is chosen', async () => {
    const harness = await visit('/servers/s1');

    for (const [id, label] of [['mods-provider', 'Provider'], ['mods-status', 'Status'], ['mods-sort', 'Sort by'], ['mods-direction', 'Direction']]) {
      expect(root(harness.fixture).querySelector(`label[for="${id}"]`)?.textContent?.trim()).toBe(label);
    }
    expect(rows(harness).slice(0, 4)).toEqual(names(0, 7, 14, 21));
    expect(control(harness, 'mods-direction').disabled).toBe(true);
    expect(query()).toEqual({});
  });

  it.each([
    ['name', 'asc', series(0, 1, 25), series(275, 1, 25)],
    ['name', 'desc', series(299, -1, 25), series(24, -1, 25)],
    // Ascending by URL value, which is also the order of the labels; equal keys go by name. `desc` is the exact reverse.
    ['status', 'asc', series(1, 5, 25), series(179, 5, 25)],
    ['status', 'desc', series(299, -5, 25), series(121, -5, 25)],
    ['provider', 'asc', series(1, 4, 25), series(203, 4, 25)],
    ['provider', 'desc', series(299, -4, 25), series(97, -4, 25)],
  ])('sorts all pages by %s %s', async (sort, direction, first, last) => {
    const harness = await visit('/servers/s1');

    await choose(harness, 'mods-sort', sort);
    await choose(harness, 'mods-direction', direction);
    expect(rows(harness)).toEqual(names(...first));
    expect(query()).toEqual(direction === 'desc' ? { sort, dir: 'desc' } : { sort });

    await goTo(harness, `${TestBed.inject(Router).url}&page=12`);
    expect(rows(harness)).toEqual(names(...last));
    expect(pagerText(harness.fixture)).toContain('Page 12 of 12');
  });

  it.each([
    ['mods-provider', 'provider', 'modrinth', 0, 4],
    ['mods-provider', 'provider', 'curseforge', 1, 4],
    ['mods-provider', 'provider', 'unknown', 2, 4],
    ['mods-provider', 'provider', 'user-created', 3, 4],
    ['mods-status', 'status', 'server-only', 0, 5],
    ['mods-status', 'status', 'client-required', 1, 5],
    ['mods-status', 'status', 'unreviewed', 2, 5],
    ['mods-status', 'status', 'provider-unavailable', 3, 5],
    ['mods-status', 'status', 'waiting', 4, 5],
  ])('filters with #%s: %s=%s', async (id, parameter, value, remainder, modulus) => {
    const harness = await visit('/servers/s1?sort=name');

    await choose(harness, id, value);

    expect(rows(harness)).toEqual(names(...series(remainder, modulus, 25)));
    expect(count(harness)).toBe(`Showing ${300 / modulus} of 300 mods`);
    expect(query()).toEqual({ sort: 'name', [parameter]: value });
  });

  it('combines every filter, returns to page 1 on a change and resets without asking the server', async () => {
    const harness = await visit('/servers/s1?from=test');

    await press(harness, 'Next');
    expect(query()).toEqual({ from: 'test', page: '2' });

    filterBy(harness.fixture, 'mod-1');
    await settle(harness.fixture);
    expect(query()).toEqual({ from: 'test', q: 'mod-1' });
    expect(count(harness)).toBe('Showing 100 of 300 mods');

    await choose(harness, 'mods-sort', 'name');
    await choose(harness, 'mods-provider', 'modrinth');
    await choose(harness, 'mods-status', 'server-only');
    expect(rows(harness)).toEqual(names(100, 120, 140, 160, 180));

    await choose(harness, 'mods-status', '');
    toggleNeedsReview(harness.fixture);
    await settle(harness.fixture);
    expect(rows(harness)).toEqual(names(112, 132, 152, 172, 192));
    expect(query()).toEqual({ from: 'test', q: 'mod-1', sort: 'name', provider: 'modrinth', review: '1' });

    await press(harness, 'Reset view');
    expect(rows(harness).slice(0, 2)).toEqual(names(0, 7));
    expect(count(harness)).toBe('Showing 300 of 300 mods');
    expect(control<HTMLInputElement>(harness, 'mods-filter').value).toBe('');
    expect(control<HTMLInputElement>(harness, 'mods-needs-review').checked).toBe(false);
    expect(query()).toEqual({ from: 'test' });
    expect(http.match(() => true)).toEqual([]);
  });

  it('restores a deep link and follows the address when it changes', async () => {
    const harness = await visit('/servers/s1?q=mod-1&review=1&provider=modrinth&sort=name&dir=desc');

    expect(rows(harness)).toEqual(names(192, 172, 152, 132, 112));
    expect(control<HTMLInputElement>(harness, 'mods-filter').value).toBe('mod-1');
    expect(control<HTMLInputElement>(harness, 'mods-needs-review').checked).toBe(true);
    expect(control(harness, 'mods-provider').value).toBe('modrinth');
    expect(control(harness, 'mods-sort').value).toBe('name');
    expect(control(harness, 'mods-direction').value).toBe('desc');

    await goTo(harness, '/servers/s1?sort=name&page=3');
    expect(rows(harness)).toEqual(names(...series(50, 1, 25)));
    expect(control<HTMLInputElement>(harness, 'mods-filter').value).toBe('');
    expect(control(harness, 'mods-provider').value).toBe('');
    expect(http.match(() => true)).toEqual([]);
  });

  it('ignores values it does not know and clamps a page past the end', async () => {
    const harness = await visit('/servers/s1?provider=nope&status=nope&sort=nope&dir=nope&page=-3');

    expect(rows(harness).slice(0, 2)).toEqual(names(0, 7));
    expect(count(harness)).toBe('Showing 300 of 300 mods');

    await goTo(harness, '/servers/s1?sort=name&page=99');
    expect(rows(harness)).toEqual(names(...series(275, 1, 25)));
  });

  it('gives another server its own address and state, and restores the first one on return', async () => {
    const harness = await visit('/servers/s1?provider=modrinth&sort=name&page=2');

    await goTo(harness, '/servers/s2');
    await serve(harness, 's2');
    expect(rows(harness).slice(0, 2)).toEqual(names(0, 7));
    expect(control(harness, 'mods-provider').value).toBe('');
    expect(query()).toEqual({});

    await goTo(harness, '/servers/s1?provider=modrinth&sort=name&page=2');
    await serve(harness, 's1');
    expect(rows(harness)).toEqual(names(...series(100, 4, 25)));
  });

  it('opens Classify below its row, sends the same request and keeps the view afterwards', async () => {
    const harness = await visit('/servers/s1?provider=modrinth&sort=name&page=2');
    const row = () => root(harness.fixture).querySelector('button[data-sha="sha-120"]')!.closest('tr')!;

    row().querySelector<HTMLButtonElement>('button[data-sha]')!.click();
    await settle(harness.fixture);

    expect(row().nextElementSibling?.querySelector('#classify-form')).not.toBeNull();
    expect(root(harness.fixture).querySelectorAll('#classify-form')).toHaveLength(1);
    expect(rows(harness)).toEqual(names(...series(100, 4, 25)));

    const reason = control<HTMLInputElement>(harness, 'reason');
    reason.value = ' checked ';
    reason.dispatchEvent(new Event('input'));
    button(harness.fixture, 'Approve').click();
    const request = http.expectOne('/ui/api/servers/s1/classification');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ sha512: 'sha-120', classification: 'SERVER_ONLY', reason: 'checked' });
    request.flush({});
    await serve(harness, 's1');

    expect(rows(harness)).toEqual(names(...series(100, 4, 25)));
    expect(query()).toEqual({ provider: 'modrinth', sort: 'name', page: '2' });
    expect(document.activeElement?.getAttribute('data-sha')).toBe('sha-120');
    expect(http.match(() => true)).toEqual([]);
  });
});
