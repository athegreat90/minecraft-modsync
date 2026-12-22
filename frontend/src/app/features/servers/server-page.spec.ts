import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { formatTimestamp } from '../../shared/format/format';
import { ServerPageView } from './server-page';

let http: HttpTestingController;

beforeEach(() => {
  Element.prototype.scrollIntoView = vi.fn();
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])] });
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
  it('opens a labelled form and focuses the reason field', async () => {
    const fixture = await open([entry(1, null)]);

    button(fixture, 'Classify').click();
    await settle(fixture);

    expect(root(fixture).querySelector('#classify-form label')?.textContent).toContain('Classification');
    expect(document.activeElement?.getAttribute('formcontrolname')).toBe('reason');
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
    ['RATE_LIMITED', 'CurseForge is unavailable right now'],
    ['UNAVAILABLE', 'CurseForge is unavailable right now'],
  ])('explains CurseForge status %s', async (curseForgeStatus, notice) => {
    expect((await openPage({ curseForgeStatus })).textContent).toContain(notice);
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
