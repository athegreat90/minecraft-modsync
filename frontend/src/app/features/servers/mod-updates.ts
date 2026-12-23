import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, input, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Observable, Subscription, forkJoin } from 'rxjs';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { CommandStates } from '../../core/api/command-state';
import { JobAction, ModRelease, ModUpdateEntry, ModUpdateJob, ModUpdateJobs, ModUpdatePreview, ModUpdateView, UpdateJobState, UpdateStatus } from '../../core/api/models';
import { runCommand } from '../../core/api/run-command';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import { LabelPipe, TimestampPipe } from '../../shared/format/format';

const PAGE_SIZE = 25;
const FIRST_POLL_MS = 2_000;
const SLOWEST_POLL_MS = 15_000;

/** States in which nothing happens without a person, so there is nothing to poll for. */
const SETTLED = new Set(['COMPLETED', 'FAILED', 'CANCELLED', 'ROLLED_BACK', 'MANUAL_INTERVENTION_REQUIRED']);

/** What an approved job is doing, in words; PREPARING and APPLYING show their file count instead. */
const WAITING_ON: Partial<Record<UpdateJobState, string>> = {
  QUEUED: 'Waiting for the agent to pick it up. This can take up to one scan interval.',
  WAITING_FOR_SERVER_STOP: 'Waiting for the Minecraft server to stop. Stop it in your server panel to continue.',
  RECONCILING: 'Checking the result.',
  ROLLING_BACK: 'Restoring the previous files.',
};

const EMPTY_COUNTS = {
  Updates: 0,
  'Up to date': 0,
  'Needs you': 0,
  Yours: 0,
  'Could not check': 0,
  'Not available': 0,
  Blocked: 0,
  Other: 0,
};

const CATEGORY: Record<UpdateStatus, keyof typeof EMPTY_COUNTS> = {
  UPDATE_AVAILABLE: 'Updates',
  UP_TO_DATE: 'Up to date',
  NO_COMPATIBLE_VERSION: 'Not available',
  PROVIDER_NOT_FOUND: 'Not available',
  PROVIDER_DISABLED: 'Not available',
  PROVIDER_UNAVAILABLE: 'Could not check',
  PROVIDER_UNAUTHORIZED: 'Could not check',
  PROVIDER_RATE_LIMITED: 'Could not check',
  ERROR: 'Could not check',
  MANUAL_DOWNLOAD_REQUIRED: 'Needs you',
  MANUAL_REVIEW_REQUIRED: 'Needs you',
  DEPENDENCY_CONFLICT: 'Needs you',
  USER_CREATED_EXCLUDED: 'Yours',
  DOWNGRADE_BLOCKED: 'Blocked',
  STALE_INVENTORY: 'Blocked',
  AGENT_UNSUPPORTED: 'Blocked',
};

/** What to do about a mod that could not be checked or was not found. */
const NEXT_STEPS: Partial<Record<UpdateStatus, string>> = {
  PROVIDER_NOT_FOUND: 'The provider does not know this file or project. Check the project, or update the mod manually.',
  PROVIDER_UNAVAILABLE: 'The provider was down or did not answer. Check again later.',
  PROVIDER_RATE_LIMITED: 'The provider rate limit was reached. Wait, then check again.',
  PROVIDER_UNAUTHORIZED: 'The provider rejected the API key. Correct the key on the server, then check again.',
  PROVIDER_DISABLED: 'The provider of this mod is turned off. Enable it on the server, then check again.',
  ERROR: 'This mod could not be checked. Check again; if it keeps failing, read the server log.',
};

interface Preview extends ModUpdatePreview {
  /** Created with the preview, so confirming twice cannot create two jobs. */
  readonly key: string;
}

interface Confirmation {
  readonly job: ModUpdateJob;
  readonly action: JobAction;
  readonly key: string;
}

/** Random request key; `crypto.randomUUID` is missing when the site is served over plain HTTP. */
function newKey(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('');
}

/** Mod updates of one server: check, select, preview, approve, follow and roll back. */
@Component({
  selector: 'ms-mod-updates',
  imports: [RouterLink, TimestampPipe, LabelPipe, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './mod-updates.html',
})
export class ModUpdatesPage implements OnInit {
  private readonly api = inject(AdminApi);
  protected readonly commands = new CommandStates(inject(DestroyRef));
  protected readonly nextSteps = NEXT_STEPS;

  /** Server id taken from the route. */
  readonly id = input.required<string>();

  protected readonly view = signal<ModUpdateView | null>(null);
  protected readonly jobs = signal<ModUpdateJobs | null>(null);
  protected readonly error = signal('');
  protected readonly notice = signal('');
  /** Chosen release per installed file hash. */
  protected readonly selection = signal<ReadonlyMap<string, ModRelease>>(new Map());
  protected readonly preview = signal<Preview | null>(null);
  protected readonly confirming = signal<Confirmation | null>(null);

  protected readonly filterText = signal('');
  protected readonly filterStatus = signal('');
  protected readonly sortBy = signal<'status' | 'name'>('status');
  private readonly requestedPage = signal(0);

  protected readonly entries = computed(() => this.view()?.entries ?? []);
  protected readonly statuses = computed(() => [...new Set(this.entries().map((e) => e.status))].sort((a, b) => a.localeCompare(b)));
  private readonly counts = computed(() => {
    const counts = { ...EMPTY_COUNTS };
    for (const { status } of this.entries()) {
      // A newer server may send a status this client does not yet know.
      const category = Object.hasOwn(CATEGORY, status) ? CATEGORY[status] : 'Other';
      counts[category]++;
    }
    return counts;
  });
  protected readonly summary = computed(() => [
    { label: 'Installed', value: this.entries().length },
    ...Object.entries(this.counts()).map(([label, value]) => ({ label, value })),
  ]);
  protected readonly incomplete = computed(() => this.counts()['Could not check'] > 0);
  protected readonly filtered = computed(() => {
    const needle = this.filterText().trim().toLowerCase();
    const status = this.filterStatus();
    const byName = (a: ModUpdateEntry, b: ModUpdateEntry) => a.name.localeCompare(b.name);
    // Updates first, up to date last: the rows an administrator can act on are on page one.
    const rank = (e: ModUpdateEntry) => {
      if (e.status === 'UPDATE_AVAILABLE') {
        return 0;
      }
      return e.status === 'UP_TO_DATE' ? 2 : 1;
    };
    return this.entries()
      .filter((e) => (!status || e.status === status) && `${e.name} ${e.fileName}`.toLowerCase().includes(needle))
      .sort(this.sortBy() === 'name' ? byName : (a, b) => rank(a) - rank(b) || byName(a, b));
  });
  protected readonly pageCount = computed(() => Math.max(1, Math.ceil(this.filtered().length / PAGE_SIZE)));
  protected readonly pageIndex = computed(() => Math.min(this.requestedPage(), this.pageCount() - 1));
  protected readonly visible = computed(() => this.filtered().slice(this.pageIndex() * PAGE_SIZE, (this.pageIndex() + 1) * PAGE_SIZE));
  /** The job that is still running or waiting, newest first. */
  protected readonly activeJob = computed(() => this.jobs()?.jobs.find((j) => !SETTLED.has(j.state)) ?? null);
  private readonly pendingHashes = computed(() => new Set(this.activeJob()?.operations.map((o) => o.replacesSha512)));
  private readonly stableUpdates = computed(() => this.entries().filter((e) => e.status === 'UPDATE_AVAILABLE' && e.stable && !this.isPending(e)));
  protected readonly stableCount = computed(() => this.stableUpdates().length);
  private readonly busy = computed(() => !!this.view()?.checking || !!this.jobs()?.jobs.some((j) => !SETTLED.has(j.state)));

  private request?: Subscription;
  /** State of every job at the previous load, to notice one that finished while this page was open. */
  private readonly seenStates = new Map<string, UpdateJobState>();
  private timer?: ReturnType<typeof setTimeout>;
  private delay = FIRST_POLL_MS;

  constructor() {
    inject(DestroyRef).onDestroy(() => this.stopLoading());
  }

  ngOnInit(): void {
    this.load();
  }

  protected check(force: boolean): void {
    this.run(force ? 'force' : 'check', this.api.checkModUpdates(this.id(), force), 'Checking for updates.');
  }

  protected allow(enabled: boolean): void {
    this.run('allow', this.api.allowModUpdates(this.id(), enabled), enabled ? 'Updates are enabled for this server.' : 'Updates are disabled for this server.');
  }

  /** True while a running job is about to replace this file. */
  protected isPending(entry: ModUpdateEntry): boolean {
    return this.pendingHashes().has(entry.sha512);
  }

  protected progress(job: ModUpdateJob): string {
    const waiting = WAITING_ON[job.state];
    if (waiting) {
      return waiting;
    }
    const verb = job.state === 'PREPARING' ? 'Preparing' : 'Applying';
    return `${verb}: ${job.completed} of ${job.total} files${job.currentFile ? ` (${job.currentFile})` : ''}`;
  }

  protected isChosen(entry: ModUpdateEntry, release: ModRelease): boolean {
    return this.selection().get(entry.sha512)?.versionId === release.versionId;
  }

  /** At most one release per file, so ticking the pre-release replaces the stable choice. */
  protected choose(entry: ModUpdateEntry, release: ModRelease, event: Event): void {
    const next = new Map(this.selection());
    if ((event.target as HTMLInputElement).checked) {
      next.set(entry.sha512, release);
    } else {
      next.delete(entry.sha512);
    }
    this.selection.set(next);
    this.preview.set(null);
  }

  /** Pre-releases are never selected in bulk. */
  protected chooseAllStable(): void {
    this.selection.set(new Map(this.stableUpdates().map((e) => [e.sha512, e.stable!])));
    this.preview.set(null);
  }

  protected showPreview(): void {
    const chosen = [...this.selection()];
    const channel = chosen.every(([, release]) => release.type === 'RELEASE') ? 'STABLE_ONLY' : 'ALL_COMPATIBLE';
    const choices = chosen.map(([sha512, release]) => ({ sha512, versionId: release.versionId }));
    this.error.set('');
    this.notice.set('');
    this.commands.for('preview').run(this.api.previewModUpdates(this.id(), choices, channel), {
      next: (preview) => this.preview.set({ ...preview, key: newKey() }),
      error: (failure) => this.error.set(describeError(failure)),
    });
  }

  protected approve(): void {
    const preview = this.preview();
    if (preview?.plan) {
      this.run('approve', this.api.approveModUpdate(this.id(), preview.plan.id, preview.key), 'Update approved. The agent applies it once the Minecraft server is stopped.', () => {
        this.preview.set(null);
        this.selection.set(new Map());
      });
    }
  }

  protected ask(job: ModUpdateJob, action: JobAction): void {
    this.confirming.set({ job, action, key: newKey() });
  }

  protected confirm(): void {
    const pending = this.confirming();
    if (pending) {
      const done = { cancel: 'Job cancelled.', close: 'Job closed.', rollback: 'Rollback approved.' }[pending.action];
      this.run('job', this.api.modUpdateJobAction(this.id(), pending.job.id, pending.action, pending.key), done, () => this.confirming.set(null));
    }
  }

  protected setFilter(event: Event): void {
    this.filterText.set((event.target as HTMLInputElement).value);
    this.requestedPage.set(0);
  }

  protected setStatus(event: Event): void {
    this.filterStatus.set((event.target as HTMLSelectElement).value);
    this.requestedPage.set(0);
  }

  protected setSort(event: Event): void {
    this.sortBy.set((event.target as HTMLSelectElement).value === 'name' ? 'name' : 'status');
    this.requestedPage.set(0);
  }

  protected go(index: number): void {
    this.requestedPage.set(index);
  }

  private run(key: string, command: Observable<unknown>, success: string, done: () => void = () => undefined): void {
    runCommand(
      command,
      { error: this.error, notice: this.notice },
      success,
      () => {
        done();
        this.delay = FIRST_POLL_MS;
        this.load();
      },
      this.commands.for(key),
    );
  }

  /** Loads both parts of the page and keeps polling, ever more slowly, while a check or a job is running. */
  private load(): void {
    this.stopLoading();
    this.request = forkJoin({ view: this.api.modUpdates(this.id()), jobs: this.api.modUpdateJobs(this.id()) }).subscribe({
      next: ({ view, jobs }) => {
        // A new check result invalidates what was selected from the old one.
        if (this.view() && this.view()?.checkedAt !== view.checkedAt) {
          this.selection.set(new Map());
          this.preview.set(null);
        }
        this.view.set(view);
        this.jobs.set(jobs);
        this.recheckAfterJob(view, jobs);
        this.pollWhileBusy();
      },
      error: (failure: unknown) => {
        this.error.set(describeError(failure));
        this.pollWhileBusy();
      },
    });
  }

  /** When a job finished while this page was open, the table still shows the old files: check again once, by itself. */
  private recheckAfterJob(view: ModUpdateView, jobs: ModUpdateJobs): void {
    const finished = jobs.jobs.some((j) => {
      const before = this.seenStates.get(j.id);
      return before !== undefined && !SETTLED.has(before) && (j.state === 'COMPLETED' || j.state === 'ROLLED_BACK');
    });
    jobs.jobs.forEach((j) => this.seenStates.set(j.id, j.state));
    if (finished && view.stale && !view.checking) {
      this.run('recheck', this.api.checkModUpdates(this.id(), false), 'Update applied. Checking the new state.');
    }
  }

  private pollWhileBusy(): void {
    if (!this.busy()) {
      this.delay = FIRST_POLL_MS;
      return;
    }
    this.timer = setTimeout(() => this.load(), this.delay);
    this.delay = Math.min(this.delay * 1.5, SLOWEST_POLL_MS);
  }

  private stopLoading(): void {
    clearTimeout(this.timer);
    this.request?.unsubscribe();
  }
}
