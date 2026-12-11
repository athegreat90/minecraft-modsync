import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, input, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Observable, Subscription, forkJoin } from 'rxjs';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { CommandStates } from '../../core/api/command-state';
import { JobAction, ModRelease, ModUpdateEntry, ModUpdateJob, ModUpdateJobs, ModUpdatePreview, ModUpdateView, UpdateStatus } from '../../core/api/models';
import { runCommand } from '../../core/api/run-command';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import { LabelPipe, TimestampPipe } from '../../shared/format/format';

const PAGE_SIZE = 25;
const FIRST_POLL_MS = 2_000;
const SLOWEST_POLL_MS = 15_000;

/** States in which nothing happens without a person, so there is nothing to poll for. */
const SETTLED = new Set(['COMPLETED', 'FAILED', 'CANCELLED', 'ROLLED_BACK', 'MANUAL_INTERVENTION_REQUIRED']);

/** Statuses that mean the check could not tell whether there is an update. */
const UNKNOWN_RESULTS = new Set<UpdateStatus>(['PROVIDER_UNAVAILABLE', 'PROVIDER_UNAUTHORIZED', 'PROVIDER_RATE_LIMITED', 'ERROR']);

/** Statuses that need the administrator to do something outside this page. */
const MANUAL_RESULTS = new Set<UpdateStatus>(['MANUAL_DOWNLOAD_REQUIRED', 'MANUAL_REVIEW_REQUIRED', 'DEPENDENCY_CONFLICT']);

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
  protected readonly summary = computed(() => {
    const all = this.entries();
    const count = (matches: (status: UpdateStatus) => boolean) => all.filter((e) => matches(e.status)).length;
    return [
      { label: 'Installed', value: all.length },
      { label: 'Updates', value: count((s) => s === 'UPDATE_AVAILABLE') },
      { label: 'Up to date', value: count((s) => s === 'UP_TO_DATE') },
      { label: 'Needs you', value: count((s) => MANUAL_RESULTS.has(s)) },
      { label: 'Yours', value: count((s) => s === 'USER_CREATED_EXCLUDED') },
      { label: 'Could not check', value: count((s) => UNKNOWN_RESULTS.has(s)) },
    ];
  });
  protected readonly incomplete = computed(() => this.entries().some((e) => UNKNOWN_RESULTS.has(e.status)));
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
  private readonly stableUpdates = computed(() => this.entries().filter((e) => e.status === 'UPDATE_AVAILABLE' && e.stable));
  protected readonly stableCount = computed(() => this.stableUpdates().length);
  private readonly busy = computed(() => !!this.view()?.checking || !!this.jobs()?.jobs.some((j) => !SETTLED.has(j.state)));

  private request?: Subscription;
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
        this.pollWhileBusy();
      },
      error: (failure: unknown) => {
        this.error.set(describeError(failure));
        this.pollWhileBusy();
      },
    });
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
