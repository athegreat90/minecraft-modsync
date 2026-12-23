import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ModUpdateEntry, ModUpdateJob, ModUpdateJobs, ModUpdateView, UpdateStatus } from '../../core/api/models';
import { ModUpdatesPage } from './mod-updates';

const BASE = '/ui/api/servers/s1/mod-updates';
let http: HttpTestingController;
let fixture: ComponentFixture<ModUpdatesPage>;

beforeEach(() => {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])] });
  http = TestBed.inject(HttpTestingController);
});

afterEach(() => {
  vi.useRealTimers();
  http.verify();
});

const release = (version: string, type: 'RELEASE' | 'BETA' = 'RELEASE') => ({ versionId: `id-${version}`, version, type, publishedAt: '2026-01-01', fileName: `${version}.jar`, size: 1 });

function view(overrides: Partial<ModUpdateView> = {}): ModUpdateView {
  return {
    serverId: 's1',
    minecraftVersion: '1.21.1',
    loader: 'neoforge',
    loaderVersion: null,
    checking: false,
    checkedAt: '2026-01-01T00:00:00Z',
    stale: false,
    failed: false,
    entries: [
      { fileName: 'current.jar', sha512: 'a', name: 'current', status: 'UP_TO_DATE' },
      { fileName: 'old.jar', sha512: 'b', name: 'old', status: 'UPDATE_AVAILABLE', stable: release('2.0'), prerelease: release('3.0', 'BETA') },
      { fileName: 'manual.jar', sha512: 'c', name: 'manual', status: 'MANUAL_DOWNLOAD_REQUIRED', stable: { ...release('9.0'), changelog: '<img src=x onerror=alert(1)>', pageUrl: 'https://www.curseforge.com/x' } },
      { fileName: 'down.jar', sha512: 'd', name: 'down', status: 'PROVIDER_UNAVAILABLE', warnings: ['try later'] },
    ],
    ...overrides,
  };
}

function job(overrides: Partial<ModUpdateJob> = {}): ModUpdateJob {
  return {
    id: 'j1',
    kind: 'UPDATE',
    state: 'COMPLETED',
    actor: 'admin',
    createdAt: '2026-01-01T00:00:00Z',
    completedAt: '2026-01-01T00:01:00Z',
    completed: 1,
    total: 1,
    currentFile: null,
    detail: null,
    operations: [{ fileName: '2.0.jar', size: 1, replaces: 'old.jar' }],
    agentResponding: false,
    cancellable: false,
    rollbackable: true,
    publication: 'PUBLISHED',
    ...overrides,
  };
}

const writable: ModUpdateJobs = { allowed: true, agentCanUpdate: true, jobs: [] };

async function settle(): Promise<void> {
  await fixture.whenStable();
  fixture.detectChanges();
}

async function answer(state: ModUpdateView = view(), jobs: ModUpdateJobs = writable): Promise<void> {
  http.expectOne(BASE).flush(state);
  http.expectOne(`${BASE}/jobs`).flush(jobs);
  await settle();
}

async function open(state?: ModUpdateView, jobs?: ModUpdateJobs): Promise<void> {
  fixture = TestBed.createComponent(ModUpdatesPage);
  fixture.componentRef.setInput('id', 's1');
  fixture.detectChanges();
  await answer(state, jobs);
}

const root = () => fixture.nativeElement as HTMLElement;
const text = () => root().textContent ?? '';
const checkboxes = () => Array.from(root().querySelectorAll<HTMLInputElement>('#updates-table input[type="checkbox"]'));

function button(label: string): HTMLButtonElement {
  const found = Array.from(root().querySelectorAll('button')).find((b) => b.textContent?.trim().startsWith(label));
  if (!found) {
    throw new Error(`No button "${label}"`);
  }
  return found;
}

async function click(element: HTMLElement): Promise<void> {
  element.click();
  await settle();
}

describe('ModUpdatesPage', () => {
  it('lists updates first, offers a checkbox only for installable ones and shows provider text as text', async () => {
    await open();

    expect(root().querySelector('#updates-table tbody tr')?.textContent).toContain('old.jar');
    expect(checkboxes().map((c) => c.getAttribute('aria-label'))).toEqual(['Update old to 2.0', 'Update old to 3.0']);
    expect(checkboxes().some((c) => c.checked)).toBe(false);
    expect(root().querySelector('pre')?.textContent).toContain('<img');
    expect(root().querySelector('pre img')).toBeNull();
    expect(text()).toContain('This check is incomplete');
  });

  it('filters by name and status', async () => {
    await open();
    const search = root().querySelector<HTMLInputElement>('#updates-filter')!;
    search.value = 'manual';
    search.dispatchEvent(new Event('input'));
    await settle();
    expect(root().querySelectorAll('#updates-table tbody tr').length).toBe(1);

    search.value = '';
    search.dispatchEvent(new Event('input'));
    const status = root().querySelector<HTMLSelectElement>('#updates-status')!;
    status.value = 'UP_TO_DATE';
    status.dispatchEvent(new Event('change'));
    const sort = root().querySelector<HTMLSelectElement>('#updates-sort')!;
    sort.value = 'name';
    sort.dispatchEvent(new Event('change'));
    await settle();
    expect(root().querySelector('#updates-table tbody')?.textContent).toContain('current.jar');
    expect(root().querySelectorAll('#updates-table tbody tr').length).toBe(1);
  });

  it('previews the stable updates and approves the plan', async () => {
    await open();

    await click(button('Select all stable updates'));
    await click(button('Preview 1 update'));
    const preview = http.expectOne(`${BASE}/plans`);
    expect(preview.request.body).toEqual({ choices: [{ sha512: 'b', versionId: 'id-2.0' }], channel: 'STABLE_ONLY' });
    preview.flush({ plan: { id: 'p1', operations: [{ fileName: '2.0.jar', size: 1, replaces: 'old.jar' }, { fileName: 'library.jar', size: 1 }] } });
    await settle();
    expect(text()).toContain('Replace old.jar with 2.0.jar');
    expect(text()).toContain('Add library.jar');
    // Nothing blocks approval here, so no warning is shown.
    expect(fixture.nativeElement.querySelector('#approve-blocked')).toBeNull();
    expect(button('Approve and apply').disabled).toBe(false);

    await click(button('Approve and apply'));
    const approval = http.expectOne(`${BASE}/jobs`);
    expect(approval.request.body.planId).toBe('p1');
    expect(approval.request.body.idempotencyKey).toMatch(/^[0-9a-f]{32}$/);
    approval.flush({ jobId: 'j1' });
    await answer();
    expect(text()).toContain('Update approved');
  });

  it('asks for a pre-release only when it was ticked, and shows why a selection cannot be installed', async () => {
    await open();

    await click(checkboxes()[1]);
    await click(button('Preview 1 update'));
    const preview = http.expectOne(`${BASE}/plans`);
    expect(preview.request.body.channel).toBe('ALL_COMPATIBLE');
    preview.flush({ problems: ['3.0.jar is incompatible with project x'] });
    await settle();

    expect(text()).toContain('3.0.jar is incompatible with project x');
    expect(() => button('Approve and apply')).toThrow();
  });

  it('does not offer approval while the agent is read-only', async () => {
    await open(view(), { allowed: false, agentCanUpdate: false, jobs: [] });

    await click(button('Select all stable updates'));
    await click(button('Preview 1 update'));
    http.expectOne(`${BASE}/plans`).flush({ plan: { id: 'p1', operations: [] } });
    await settle();

    expect(button('Approve and apply').disabled).toBe(true);
    // The reason is next to the button, not only in the card above.
    const blocked = fixture.nativeElement.querySelector('#preview #approve-blocked') as HTMLElement;
    expect(blocked.textContent).toContain('Updates are disabled for this server');
    expect(blocked.textContent).toContain('The assigned agent is read-only');
    expect(button('Approve and apply').getAttribute('aria-describedby')).toBe('approve-blocked');

    await click(button('Enable updates'));
    const allow = http.expectOne(`${BASE}/enabled`);
    expect(allow.request.body).toEqual({ enabled: true });
    allow.flush({});
    await answer();
  });

  it('names only the missing condition next to the approve button', async () => {
    await open(view(), { allowed: true, agentCanUpdate: false, jobs: [] });
    await click(button('Select all stable updates'));
    await click(button('Preview 1 update'));
    http.expectOne(`${BASE}/plans`).flush({ plan: { id: 'p1', operations: [] } });
    await settle();

    const blocked = (fixture.nativeElement.querySelector('#preview #approve-blocked') as HTMLElement).textContent;
    expect(blocked).toContain('read-only');
    expect(blocked).not.toContain('disabled for this server');
  });

  it('rolls back only after a confirmation', async () => {
    await open(view(), { ...writable, jobs: [job()] });

    await click(button('Roll back'));
    expect(text()).toContain('The world is not restored');
    await click(button('Confirm'));
    const rollback = http.expectOne(`${BASE}/jobs/j1/rollback`);
    expect(rollback.request.body.idempotencyKey).toBeTruthy();
    rollback.flush({ jobId: 'j2' });
    await answer();
  });

  it('keeps polling while a check runs and stops when it is done', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    await open(view({ checking: true, checkedAt: null, entries: [] }));

    vi.advanceTimersByTime(2_000);
    await answer();
    vi.advanceTimersByTime(60_000);

    expect(http.match(BASE)).toHaveLength(0);
  });

  describe('after an approved update', () => {
    const running = (state: ModUpdateJob['state'] = 'WAITING_FOR_SERVER_STOP') =>
      job({ id: 'j2', state, completedAt: null, completed: 0, rollbackable: false, agentResponding: true, operations: [{ fileName: '2.0.jar', size: 1, replaces: 'old.jar', replacesSha512: 'b' }] });
    const finished = () => job({ id: 'j2', operations: running().operations });

    /** Opens with a running job, then polls once and answers with the given state. */
    async function poll(first: ModUpdateJob, next: ModUpdateJob, nextView: Partial<ModUpdateView>): Promise<void> {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
      await open(view(), { ...writable, jobs: [first] });
      vi.advanceTimersByTime(2_000);
      await answer(view(nextView), { ...writable, jobs: [next] });
    }

    it('says what the job waits for and marks the mod it will replace', async () => {
      await open(view(), { ...writable, jobs: [running()] });

      expect(root().querySelector('#in-progress')?.textContent).toContain('Waiting for the Minecraft server to stop');
      expect(root().querySelector('#in-progress')?.textContent).toContain('old.jar → 2.0.jar');
      expect(text()).toContain('Update pending: Waiting for server stop');
      expect(checkboxes()).toHaveLength(0);
      expect(button('Select all stable updates').disabled).toBe(true);
    });

    it('shows the file count while applying and warns when the agent stops answering', async () => {
      await open(view(), { ...writable, jobs: [{ ...running('APPLYING'), completed: 1, total: 3, currentFile: '2.0.jar', agentResponding: false }] });

      expect(root().querySelector('#in-progress')?.textContent).toContain('Applying: 1 of 3 files (2.0.jar)');
      expect(root().querySelector('#in-progress')?.textContent).toContain('The agent is not responding.');
    });

    it('checks again once, by itself, when the job finishes and the inventory changed', async () => {
      await poll(running(), finished(), { stale: true });

      const check = http.expectOne(`${BASE}/check`);
      expect(check.request.body).toEqual({ force: false });
      check.flush({});
      await answer(view({ stale: true, checking: true }), { ...writable, jobs: [finished()] });
      expect(root().querySelector('#in-progress')).toBeNull();

      vi.advanceTimersByTime(2_000);
      await answer(view({ checkedAt: '2026-01-02T00:00:00Z' }), { ...writable, jobs: [finished()] });
      vi.advanceTimersByTime(60_000);
      expect(http.match(`${BASE}/check`)).toHaveLength(0);
      expect(http.match(BASE)).toHaveLength(0);
    });

    it('does not check when the inventory did not change', async () => {
      await poll(running(), finished(), { stale: false });
      expect(http.match(`${BASE}/check`)).toHaveLength(0);
    });

    it('leaves a job that was already finished when the page opened alone', async () => {
      await open(view({ stale: true }), { ...writable, jobs: [finished()] });
      expect(http.match(`${BASE}/check`)).toHaveLength(0);
      expect(text()).toContain('The mods changed since the last check');
    });
  });

  it('warns about old results and starts a forced check', async () => {
    await open(view({ failed: true, stale: true }));
    expect(text()).toContain('The last check failed');
    expect(button('Select all stable updates').disabled).toBe(true);

    await click(button('Check again without cache'));
    const check = http.expectOne(`${BASE}/check`);
    expect(check.request.body).toEqual({ force: true });
    check.flush({});
    await answer();
  });
});

describe('ModUpdatesPage provider status guidance', () => {
  const statusCell = () => root().querySelector('#updates-table tbody td[data-label="Status"]')?.textContent ?? '';

  it.each<[UpdateStatus, RegExp]>([
    ['PROVIDER_NOT_FOUND', /check the|classify|replace|manually/i],
    ['PROVIDER_RATE_LIMITED', /wait/i],
    ['PROVIDER_UNAVAILABLE', /try again|check again|retry|later/i],
  ])('says what to do next for %s', async (status, action) => {
    await open(view({ entries: [{ fileName: 'sodium.jar', sha512: 'a', name: 'sodium', status }] }));

    expect(statusCell()).toMatch(/provider/i);
    expect(statusCell()).toMatch(action);
  });

  it('adds no guidance to a mod that is up to date', async () => {
    await open(view({ entries: [{ fileName: 'sodium.jar', sha512: 'a', name: 'sodium', status: 'UP_TO_DATE' }] }));

    expect(statusCell().trim()).toBe('Up to date');
  });
});

describe('ModUpdatesPage summary', () => {
  type Card = 'Updates' | 'Up to date' | 'Needs you' | 'Yours' | 'Could not check' | 'Not available' | 'Blocked' | 'Other';
  const CARDS: readonly Card[] = ['Updates', 'Up to date', 'Needs you', 'Yours', 'Could not check', 'Not available', 'Blocked', 'Other'];

  /** Written out independently of the component; the type forces one assignment per wire status. */
  const CARD_OF: Record<UpdateStatus, Card> = {
    UPDATE_AVAILABLE: 'Updates',
    UP_TO_DATE: 'Up to date',
    MANUAL_DOWNLOAD_REQUIRED: 'Needs you',
    MANUAL_REVIEW_REQUIRED: 'Needs you',
    DEPENDENCY_CONFLICT: 'Needs you',
    USER_CREATED_EXCLUDED: 'Yours',
    PROVIDER_UNAVAILABLE: 'Could not check',
    PROVIDER_UNAUTHORIZED: 'Could not check',
    PROVIDER_RATE_LIMITED: 'Could not check',
    ERROR: 'Could not check',
    NO_COMPATIBLE_VERSION: 'Not available',
    PROVIDER_NOT_FOUND: 'Not available',
    PROVIDER_DISABLED: 'Not available',
    DOWNGRADE_BLOCKED: 'Blocked',
    STALE_INVENTORY: 'Blocked',
    AGENT_UNSUPPORTED: 'Blocked',
  };
  const STATUSES = Object.keys(CARD_OF) as UpdateStatus[];
  /** The only statuses that make a check incomplete. */
  const INCOMPLETE: readonly UpdateStatus[] = ['PROVIDER_UNAVAILABLE', 'PROVIDER_UNAUTHORIZED', 'PROVIDER_RATE_LIMITED', 'ERROR'];

  /** A status a newer server may send before this page knows it. */
  const unknown = (wire = 'FUTURE_STATUS') => wire as UpdateStatus;
  const repeat = (status: UpdateStatus, times: number): UpdateStatus[] => Array<UpdateStatus>(times).fill(status);

  /** What the cards must show for these statuses, whatever order they arrive in. */
  function expected(statuses: readonly UpdateStatus[]): Record<string, number> {
    const totals: Record<string, number> = { Installed: statuses.length, ...Object.fromEntries(CARDS.map((card) => [card, 0])) };
    for (const status of statuses) {
      totals[(CARD_OF as Record<string, Card>)[status] ?? 'Other']++;
    }
    return totals;
  }

  const entries = (statuses: readonly UpdateStatus[]): ModUpdateEntry[] =>
    statuses.map((status, i) => ({ fileName: `mod-${String(i).padStart(2, '0')}.jar`, sha512: `h${i}`, name: `mod-${String(i).padStart(2, '0')}`, status }));

  const shown = () =>
    Object.fromEntries(Array.from(root().querySelectorAll('#summary .col')).map((card) => [card.querySelector('dt')!.textContent!.trim(), Number(card.querySelector('dd')!.textContent!.trim())]));
  const incompleteWarning = () => text().includes('This check is incomplete');
  const rows = () => root().querySelectorAll('#updates-table tbody tr').length;

  async function search(value: string): Promise<void> {
    const input = root().querySelector<HTMLInputElement>('#updates-filter')!;
    input.value = value;
    input.dispatchEvent(new Event('input'));
    await settle();
  }

  async function filterStatus(value: string): Promise<void> {
    const select = root().querySelector<HTMLSelectElement>('#updates-status')!;
    select.value = value;
    select.dispatchEvent(new Event('change'));
    await settle();
  }

  it('knows all 16 wire statuses', () => {
    expect(STATUSES).toHaveLength(16);
  });

  it('shows no summary without results', async () => {
    await open(view({ entries: [] }));

    expect(root().querySelector('#summary')).toBeNull();
    expect(text()).toContain('No results yet');
  });

  it.each(STATUSES)('counts a lone %s in exactly one card', async (status) => {
    await open(view({ entries: entries([status]) }));

    expect(shown()).toEqual(expected([status]));
    expect(incompleteWarning()).toBe(INCOMPLETE.includes(status));
  });

  it('sums every card except Installed to the installed count', async () => {
    const all = STATUSES;
    await open(view({ entries: entries(all) }));

    const { Installed, ...cards } = shown();
    expect({ Installed, ...cards }).toEqual(expected(all));
    expect(Installed).toBe(16);
    expect(Object.values(cards).reduce((sum, n) => sum + n, 0)).toBe(Installed);
  });

  it('counts repeated and mixed statuses once each', async () => {
    const mixed = [
      ...repeat('NO_COMPATIBLE_VERSION', 3),
      ...repeat('PROVIDER_NOT_FOUND', 2),
      'DOWNGRADE_BLOCKED',
      'STALE_INVENTORY',
      ...repeat('UP_TO_DATE', 2),
      'ERROR',
      unknown('FUTURE_A'),
      unknown('FUTURE_B'),
    ] satisfies UpdateStatus[];
    await open(view({ entries: entries(mixed) }));

    expect(shown()).toEqual(expected(mixed));
    expect(shown()).toMatchObject({ Installed: 12, 'Not available': 5, Blocked: 2, 'Up to date': 2, 'Could not check': 1, Other: 2 });
  });

  it('counts a status the page does not know as Other, never as a failed check', async () => {
    await open(view({ entries: entries([unknown(), unknown('NEW_ONE')]) }));

    expect(shown()).toMatchObject({ Installed: 2, Other: 2, 'Could not check': 0, 'Not available': 0, Blocked: 0 });
    expect(incompleteWarning()).toBe(false);
  });

  it('warns about an incomplete check for the four incomplete statuses only', async () => {
    await open(view({ entries: entries([...STATUSES.filter((s) => !INCOMPLETE.includes(s)), unknown()]) }));

    expect(incompleteWarning()).toBe(false);
    expect(shown()['Could not check']).toBe(0);
  });

  it('recounts after a refresh', async () => {
    await open(view({ entries: entries(['UP_TO_DATE', 'ERROR', 'PROVIDER_NOT_FOUND']) }));
    expect(shown()).toEqual(expected(['UP_TO_DATE', 'ERROR', 'PROVIDER_NOT_FOUND']));
    expect(incompleteWarning()).toBe(true);

    await click(button('Check again without cache'));
    http.expectOne(`${BASE}/check`).flush({});
    const next: UpdateStatus[] = ['UPDATE_AVAILABLE', 'UP_TO_DATE', 'UP_TO_DATE', unknown(), 'AGENT_UNSUPPORTED'];
    await answer(view({ checkedAt: '2026-01-02T00:00:00Z', entries: entries(next) }));

    expect(shown()).toEqual(expected(next));
    expect(incompleteWarning()).toBe(false);
  });

  it('keeps the full summary through filters and paging', async () => {
    const all = [...STATUSES, ...STATUSES, unknown(), unknown('NEW_ONE'), unknown()];
    await open(view({ entries: entries(all) }));
    const full = expected(all);
    expect(full['Installed']).toBe(35);
    expect(rows()).toBe(25);
    expect(shown()).toEqual(full);

    await search('mod-03');
    expect(rows()).toBe(1);
    expect(shown()).toEqual(full);

    await search('no such mod');
    expect(text()).toContain('No mods match.');
    expect(shown()).toEqual(full);

    await search('');
    await filterStatus('NO_COMPATIBLE_VERSION');
    expect(rows()).toBe(2);
    expect(shown()).toEqual(full);

    await filterStatus('FUTURE_STATUS');
    expect(rows()).toBe(2);
    expect(shown()).toEqual(full);

    await filterStatus('');
    await click(button('Next'));
    expect(text()).toContain('Page 2 of 2');
    expect(rows()).toBe(10);
    expect(shown()).toEqual(full);
  });

  it('shows the read-only hint before the Enable button next to unchanged cards', async () => {
    await open(view(), { allowed: false, agentCanUpdate: false, jobs: [] });

    const section = root().querySelector('section[aria-labelledby="writing"]')!;
    const hint = Array.from(section.querySelectorAll('p')).find((p) => p.textContent?.includes('The assigned agent is read-only'));
    expect(hint).toBeDefined();
    expect(hint!.compareDocumentPosition(button('Enable updates')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(shown()).toEqual(expected(['UP_TO_DATE', 'UPDATE_AVAILABLE', 'MANUAL_DOWNLOAD_REQUIRED', 'PROVIDER_UNAVAILABLE']));
  });
});
