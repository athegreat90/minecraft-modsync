import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, Injector, OnChanges, afterNextRender, computed, inject, input, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { Observable, Subject, Subscription, takeUntil } from 'rxjs';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { CommandStates } from '../../core/api/command-state';
import { runCommand } from '../../core/api/run-command';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import {
  CLASSIFICATIONS,
  Classification,
  EntryRow,
  ManualPreview,
  POLICIES,
  PublicationPolicy,
  ServerPage,
} from '../../core/api/models';
import { AgePipe, LabelPipe, TimestampPipe } from '../../shared/format/format';
import { MarkPanel } from '../user-created/mark-panel';
import { ManualPublicationPanel, accessRefused, outcomeOf, publicationRefused } from './manual-publication';
import { SuggestionsPanel } from './suggestions';

/** Rows per page in the mods table. */
const MODS_PAGE_SIZE = 25;
/** Most files one bulk registration accepts. */
const BULK_LIMIT = 100;
/** Publication attempts per page of the history. */
const HISTORY_PAGE_SIZE = 5;

/** One server: scanned mods with classification, publication policy and history, client coverage and the latest manifest. */
@Component({
  selector: 'ms-server-page',
  imports: [ReactiveFormsModule, RouterLink, TimestampPipe, AgePipe, LabelPipe, MarkPanel, ManualPublicationPanel, SuggestionsPanel, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './server-page.html',
})
export class ServerPageView implements OnChanges {
  private readonly api = inject(AdminApi);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  /** Emits when the route switches to another server, which ends the running commands of the one that was left. */
  private readonly left = new Subject<void>();
  /** The latest page request; a newer one replaces it. */
  private loading?: Subscription;
  /** Progress of each action and each row, so one running command never marks another button as busy. */
  protected readonly commands = new CommandStates(this.destroyRef);

  /** Server id taken from the route (`/servers/:id`). */
  readonly id = input.required<string>();

  protected readonly policies = POLICIES;
  protected readonly bulkLimit = BULK_LIMIT;
  protected readonly classifications = CLASSIFICATIONS;
  /** Loaded page; `null` while loading. */
  protected readonly page = signal<ServerPage | null>(null);
  protected readonly error = signal('');
  protected readonly notice = signal('');
  /** The mod currently being classified. */
  protected readonly selected = signal<EntryRow | null>(null);
  /** The manual publication waiting for a decision. */
  protected readonly preview = signal<ManualPreview | null>(null);
  /** The confirmed publication whose answer was lost; the next page load tells what became of it. */
  protected readonly unsettled = signal<ManualPreview | null>(null);

  /** Case-insensitive file name filter of the mods table. */
  protected readonly marking = signal<readonly EntryRow[] | null>(null);
  protected readonly chosen = signal<ReadonlySet<string>>(new Set());
  protected readonly removing = signal<string | null>(null);
  protected readonly chosenEntries = computed(() => (this.page()?.entries ?? []).filter((e) => this.chosen().has(e.sha512)));
  protected readonly userCreatedCount = computed(() => (this.page()?.entries ?? []).filter((e) => e.userCreated).length);

  protected readonly filterText = signal('');
  /** When set, the mods table lists only mods a person has to classify; files automatic publication is still settling are left out. */
  protected readonly needsReview = signal(false);
  private readonly requestedPage = signal(0);

  /** Mods matching the filter and the "Needs review" toggle. */
  protected readonly filtered = computed(() => {
    const needle = this.filterText().trim().toLowerCase();
    const onlyUnreviewed = this.needsReview();
    return (this.page()?.entries ?? []).filter(
      (e) => (!onlyUnreviewed || (e.classification === null && e.reviewState !== 'PENDING_PROVIDER' && e.reviewState !== 'AWAITING_EVALUATION')) && e.fileName.toLowerCase().includes(needle),
    );
  });
  protected readonly pageCount = computed(() => Math.max(1, Math.ceil(this.filtered().length / MODS_PAGE_SIZE)));
  /** Zero-based page shown; clamped because a reload can shrink the list. */
  protected readonly pageIndex = computed(() => Math.min(this.requestedPage(), this.pageCount() - 1));
  protected readonly visibleMods = computed(() => {
    const start = this.pageIndex() * MODS_PAGE_SIZE;
    return this.filtered().slice(start, start + MODS_PAGE_SIZE);
  });

  protected readonly historyOpen = signal(false);
  /** Zero-based page of the publication history; page 0 holds the newest attempts. */
  protected readonly historyPage = signal(0);
  /** Id of the attempt whose details are shown. */
  protected readonly openAttempt = signal<number | null>(null);
  protected readonly historyPageCount = computed(() => Math.ceil((this.page()?.history.length ?? 0) / HISTORY_PAGE_SIZE));
  protected readonly visibleHistory = computed(() => {
    const start = this.historyPage() * HISTORY_PAGE_SIZE;
    return (this.page()?.history ?? []).slice(start, start + HISTORY_PAGE_SIZE);
  });

  protected readonly policyForm = new FormGroup({
    policy: new FormControl<PublicationPolicy>('MANUAL', { nonNullable: true }),
  });
  protected readonly classifyForm = new FormGroup({
    classification: new FormControl<Exclude<Classification, 'UNKNOWN'>>('CLIENT_REQUIRED', { nonNullable: true }),
    reason: new FormControl('', { nonNullable: true, validators: [Validators.required, Validators.maxLength(500)] }),
  });

  /** The router reuses this component for another server: nothing of the previous one may carry over. */
  ngOnChanges(): void {
    this.left.next();
    this.page.set(null);
    this.error.set('');
    this.notice.set('');
    this.selected.set(null);
    this.preview.set(null);
    this.unsettled.set(null);
    this.marking.set(null);
    this.chosen.set(new Set());
    this.removing.set(null);
    this.filterText.set('');
    this.needsReview.set(false);
    this.requestedPage.set(0);
    this.load();
  }

  /** Scrolls to a section of this page and moves focus there; the link itself only updates the address. */
  protected jump(targetId: string): void {
    const target = this.host.nativeElement.querySelector<HTMLElement>(`#${targetId}`);
    target?.scrollIntoView();
    target?.focus({ preventScroll: true });
  }

  /** Shows another page of the publication history; the pager stays focusable at both ends, so it can ask for a page that does not exist. */
  protected goHistory(index: number): void {
    if (index >= 0 && index < this.historyPageCount()) {
      this.historyPage.set(index);
      this.openAttempt.set(null);
    }
  }

  /** Saves the chosen publication policy. */
  protected savePolicy(): void {
    this.run('policy', this.api.setPolicy(this.id(), this.policyForm.controls.policy.value), 'Publication policy saved.');
  }

  /** Requests re-evaluation of automatic publication. */
  protected reevaluate(): void {
    this.run('reevaluate', this.api.reevaluate(this.id()), 'Re-evaluation requested.');
  }

  /** Asks what publishing the accepted inventory would do; nothing is published. */
  protected previewManifest(): void {
    this.error.set('');
    this.notice.set('');
    this.preview.set(null);
    this.commands.for('preview').run(this.api.previewPublication(this.id()).pipe(takeUntil(this.left)), {
      next: (preview) => this.preview.set(preview),
      error: (failure) => {
        this.error.set(describeError(failure));
        this.closePreview();
      },
    });
  }

  /** Publishes the open preview. It is sent once: after any failure only a new preview can be confirmed. */
  protected publishManifest(): void {
    const preview = this.preview();
    if (!preview?.previewId) {
      return;
    }
    this.error.set('');
    this.notice.set('');
    this.commands.for('publish').run(this.api.publishPreview(this.id(), preview.previewId).pipe(takeUntil(this.left)), {
      next: ({ revision }) => {
        this.notice.set(`Revision ${revision} published.`);
        this.closePreview();
        this.load();
      },
      error: (failure) => this.publicationFailed(preview, failure),
    });
  }

  /** Closes the preview and returns focus to the button that opened it. */
  protected closePreview(): void {
    this.preview.set(null);
    afterNextRender(() => this.host.nativeElement.querySelector<HTMLElement>('#preview-manifest')?.focus(), { injector: this.injector });
  }

  /** Opens the classification form for one mod and brings it into view, because it sits far from long mod lists. */
  protected select(entry: EntryRow): void {
    this.selected.set(entry);
    this.classifyForm.reset({
      classification: entry.classification && entry.classification !== 'UNKNOWN' ? entry.classification : 'CLIENT_REQUIRED',
      reason: '',
    });
    afterNextRender(
      () => {
        const form = this.host.nativeElement.querySelector<HTMLElement>('#classify-form');
        form?.scrollIntoView({ block: 'center' });
        form?.querySelector<HTMLInputElement>('input[formcontrolname="reason"]')?.focus();
      },
      { injector: this.injector },
    );
  }

  /** Closes the classification form and returns focus to the button that opened it. */
  protected canMark(entry: EntryRow): boolean {
    return !entry.userCreated && (entry.modIds?.length ?? 0) > 0;
  }

  protected choose(entry: EntryRow, event: Event): void {
    const next = new Set(this.chosen());
    if ((event.target as HTMLInputElement).checked) {
      next.add(entry.sha512);
    } else {
      next.delete(entry.sha512);
    }
    this.chosen.set(next);
  }

  protected mark(entries: readonly EntryRow[]): void {
    this.error.set('');
    this.notice.set('');
    this.marking.set(entries);
  }

  protected marked(message: string): void {
    this.marking.set(null);
    this.chosen.set(new Set());
    this.notice.set(message);
    this.load();
  }

  protected removeRegistration(entry: EntryRow): void {
    const registration = entry.userCreated;
    if (registration) {
      this.run('remove:' + entry.sha512, this.api.removeUserCreated(registration.registrationId), 'Registration removed.', () => this.removing.set(null));
    }
  }

  protected cancel(): void {
    this.closeClassify();
  }

  /** Applies a new file name filter and goes back to the first page. */
  protected setFilter(event: Event): void {
    this.filterText.set((event.target as HTMLInputElement).value);
    this.requestedPage.set(0);
  }

  /** Switches the "Needs review" toggle and goes back to the first page. */
  protected setNeedsReview(event: Event): void {
    this.needsReview.set((event.target as HTMLInputElement).checked);
    this.requestedPage.set(0);
  }

  /** Shows another page of the mods table. */
  protected go(index: number): void {
    this.requestedPage.set(index);
  }

  /** Approves the classification of the selected mod. */
  protected saveClassification(): void {
    const entry = this.selected();
    if (!entry || this.classifyForm.invalid) {
      this.classifyForm.markAllAsTouched();
      return;
    }
    const { classification, reason } = this.classifyForm.getRawValue();
    this.run('classify', this.api.classify(this.id(), entry.sha512, classification, reason.trim()), 'Classification saved.', () =>
      this.closeClassify(),
    );
  }

  private closeClassify(): void {
    const sha = this.selected()?.sha512;
    this.selected.set(null);
    afterNextRender(
      () => {
        const buttons = Array.from(this.host.nativeElement.querySelectorAll<HTMLButtonElement>('button[data-sha]'));
        buttons.find((b) => b.dataset['sha'] === sha)?.focus();
      },
      { injector: this.injector },
    );
  }

  /** A refusal is reported as it is; when the answer was lost, the page is read again before anything is said about the outcome. */
  private publicationFailed(preview: ManualPreview, failure: unknown): void {
    if (accessRefused(failure) || publicationRefused(failure)) {
      this.error.set(describeError(failure));
      this.closePreview();
      if (!accessRefused(failure)) {
        this.load();
      }
      return;
    }
    this.preview.set(null);
    this.unsettled.set(preview);
    this.load();
  }

  /** Says what became of a publication whose answer was lost; `page` is null when the server state could not be read either. */
  private settlePublication(preview: ManualPreview, page: ServerPage | null): void {
    this.unsettled.set(null);
    const outcome = page ? outcomeOf(preview, page) : 'unknown';
    if (outcome === 'published') {
      this.notice.set(`Revision ${preview.revision} is published. The answer was lost, so this was read from the publication history.`);
    } else if (outcome === 'unpublished') {
      this.error.set(`Revision ${preview.revision} is not published. The answer was lost, so the server may still be working on it: reload the page before you preview again.`);
    } else {
      this.error.set(`It is unknown whether revision ${preview.revision} was published. Reload the page and check the publication history before you preview again.`);
    }
    this.closePreview();
  }

  private load(): void {
    this.loading?.unsubscribe();
    this.loading = this.api.server(this.id()).pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (page) => {
        this.page.set(page);
        this.preview.set(null);
        this.historyOpen.set(false);
        this.historyPage.set(0);
        this.openAttempt.set(null);
        this.policyForm.setValue({ policy: page.policy });
        const unsettled = this.unsettled();
        if (unsettled) {
          this.settlePublication(unsettled, page);
        }
      },
      error: (failure: unknown) => {
        const unsettled = this.unsettled();
        if (unsettled) {
          this.settlePublication(unsettled, null);
        } else {
          this.error.set(describeError(failure));
        }
      },
    });
  }

  private run(key: string, command: Observable<unknown>, success: string, done: () => void = () => undefined): void {
    runCommand(
      command.pipe(takeUntil(this.left)),
      { error: this.error, notice: this.notice },
      success,
      () => {
        done();
        this.load();
      },
      this.commands.for(key),
    );
  }
}
