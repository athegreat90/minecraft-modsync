import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ModUpdateJob, ModUpdateJobs, ModUpdateView } from '../../core/api/models';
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
