import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, Injector, OnChanges, OnInit, afterNextRender, computed, inject, input, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink, convertToParamMap } from '@angular/router';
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
import { DEFAULT_VIEW, InventoryView, PROVIDER_OPTIONS, SORT_OPTIONS, STATUS_OPTIONS, applyView, parseView, withView } from './inventory-view';
import { ManualPublicationPanel, accessRefused, outcomeOf, publicationRefused } from './manual-publication';
import { SuggestionsPanel } from './suggestions';

/** Rows per page in the mods table. */
const MODS_PAGE_SIZE = 25;
/** Most files one bulk registration accepts. */
const BULK_LIMIT = 100;
/** Publication attempts per page of the history. */
const HISTORY_PAGE_SIZE = 5;
/** Why the first read of a server failed, for statuses that arrive without a message of their own. */
const LOAD_CAUSES: Readonly<Record<number, string>> = {
  404: 'It was not found; it may no longer be registered.',
  409: 'ModSync refused the read because it conflicts with the current state of the server.',
  502: 'The proxy in front of ModSync got no valid answer from it.',
  503: 'ModSync is temporarily unavailable.',
};

/** A message sent by the server wins over the cause guessed from the status; a blank one counts as none. Never empty. */
function loadFailureCause(failure: unknown): string {
  if (!(failure instanceof HttpErrorResponse)) {
    return describeError(failure);
  }
  const sent = typeof failure.error?.message === 'string' ? describeError(failure).trim() : '';
  return sent || LOAD_CAUSES[failure.status] || describeError(new HttpErrorResponse({ status: failure.status }));
}

/** One server: scanned mods with classification, publication policy and history, client coverage and the latest manifest. */
@Component({
  selector: 'ms-server-page',
  imports: [ReactiveFormsModule, RouterLink, TimestampPipe, AgePipe, LabelPipe, MarkPanel, ManualPublicationPanel, SuggestionsPanel, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './server-page.html',
  // Below md the stacked table makes every cell a flex row, which would squeeze the classification form; this one stays a block.
  styles: `
    @media (max-width: 767.98px) {
      td.ms-classify-cell {
        display: block;
      }
    }
  `,
})
export class ServerPageView implements OnChanges, OnInit {
  private readonly api = inject(AdminApi);
  private readonly router = inject(Router);
  private readonly route = inject(ActivatedRoute);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  /** Emits when the route switches to another server, which ends the running commands of the one that was left. */
  private readonly left = new Subject<void>();
  /** The latest page request; a newer one replaces it. */
  private loading?: Subscription;
  /** The mod just classified, until the reload shows where it went. */
  private following?: string;
  /** The row whose button opened the registration panel; undefined when the bulk button did. */
  private markedRow?: string;
  /** Progress of each action and each row, so one running command never marks another button as busy. */
  protected readonly commands = new CommandStates(this.destroyRef);

  /** Server id taken from the route (`/servers/:id`). */
  readonly id = input.required<string>();

  protected readonly policies = POLICIES;
  protected readonly bulkLimit = BULK_LIMIT;
  protected readonly classifications = CLASSIFICATIONS;
  /** Loaded page; `null` while loading. */
  protected readonly page = signal<ServerPage | null>(null);
  /** Why there is no page to show; a failed command or refresh of a shown page uses `error` instead. */
  protected readonly loadFailure = signal('');
  protected readonly error = signal('');
  protected readonly notice = signal('');
  /** The mod currently being classified. */
  protected readonly selected = signal<EntryRow | null>(null);
  /** The manual publication waiting for a decision. */
  protected readonly preview = signal<ManualPreview | null>(null);
  /** The confirmed publication whose answer was lost; the next page load tells what became of it. */
  protected readonly unsettled = signal<ManualPreview | null>(null);

  protected readonly marking = signal<readonly EntryRow[] | null>(null);
  protected readonly chosen = signal<ReadonlySet<string>>(new Set());
  protected readonly removing = signal<string | null>(null);
  protected readonly chosenEntries = computed(() => (this.page()?.entries ?? []).filter((e) => this.chosen().has(e.sha512)));
  protected readonly userCreatedCount = computed(() => (this.page()?.entries ?? []).filter((e) => e.userCreated).length);

  protected readonly providerOptions = PROVIDER_OPTIONS;
  protected readonly statusOptions = STATUS_OPTIONS;
  protected readonly sortOptions = SORT_OPTIONS;
  /** Filters, sort and page of the mods table; mirrored in the address of this server's route. */
  protected readonly view = signal(DEFAULT_VIEW);

  /** Mods the view asks for, in its order. */
  protected readonly filtered = computed(() => applyView(this.page()?.entries ?? [], this.view()));
  protected readonly pageCount = computed(() => Math.max(1, Math.ceil(this.filtered().length / MODS_PAGE_SIZE)));
  /** Zero-based page shown; clamped because a reload can shrink the list. */
  protected readonly pageIndex = computed(() => Math.min(this.view().page, this.pageCount() - 1));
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
    this.following = undefined;
    this.view.set(parseView(this.routed() ? this.route.snapshot.queryParamMap : convertToParamMap({})));
    this.load();
  }

  /** Follows the address on back, forward and links. */
  ngOnInit(): void {
    this.route.queryParamMap.pipe(takeUntilDestroyed(this.destroyRef)).subscribe((params) => {
      // While the router switches servers, the address is already the next one's: `ngOnChanges` reads it then.
      if (this.routed()) {
        this.view.set(parseView(params));
      }
    });
  }

  /** Reads the server again after its first read failed; it never repeats a write. */
  protected retry(): void {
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

  /** Opens the classification form below the row of one mod and brings both into view. */
  protected select(entry: EntryRow): void {
    this.selected.set(entry);
    this.classifyForm.reset({
      classification: entry.classification && entry.classification !== 'UNKNOWN' ? entry.classification : 'CLIENT_REQUIRED',
      reason: '',
    });
    afterNextRender(
      () => {
        const form = this.host.nativeElement.querySelector<HTMLElement>('#classify-form');
        // Instant, because the page's smooth scrolling would still be running when focus is placed.
        form?.closest('tr')?.previousElementSibling?.scrollIntoView({ block: 'start', behavior: 'instant' });
        // Focusing alone may centre the field and push the row out of view.
        form?.querySelector<HTMLSelectElement>('#classification')?.focus({ preventScroll: true });
        const reason = form?.querySelector<HTMLInputElement>('#reason');
        // On a short screen Reason can still be below the fold: move only as far as it takes to show it.
        if (reason && reason.getBoundingClientRect().bottom > document.documentElement.clientHeight) {
          reason.scrollIntoView({ block: 'nearest', behavior: 'instant' });
        }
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

  /** Opens the registration panel; `row` is the file whose button opened it, absent for the bulk button. */
  protected mark(entries: readonly EntryRow[], row?: string): void {
    this.error.set('');
    this.notice.set('');
    this.markedRow = row;
    this.marking.set(entries);
  }

  /** Closes the registration panel unsaved and returns focus to its trigger, or to the mods heading when that is gone. */
  protected closeMarking(): void {
    const row = this.markedRow;
    this.marking.set(null);
    afterNextRender(
      () => {
        const host = this.host.nativeElement;
        const trigger = row ? this.rowButton('data-mark-sha', row) : host.querySelector<HTMLElement>('#mark-selected:enabled');
        (trigger ?? host.querySelector<HTMLElement>('#mods'))?.focus();
      },
      { injector: this.injector },
    );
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

  /** Applies a new file name filter; typing replaces the history entry instead of adding one per key. */
  protected setFilter(event: Event): void {
    this.show({ q: (event.target as HTMLInputElement).value }, true);
  }

  /** Switches the "Needs review" toggle. */
  protected setNeedsReview(event: Event): void {
    this.show({ review: (event.target as HTMLInputElement).checked });
  }

  /** Applies the choice of the provider, status, sort or direction control. */
  protected choice(name: 'provider' | 'status' | 'sort' | 'dir', event: Event): void {
    this.show({ [name]: (event.target as HTMLSelectElement).value });
  }

  /** Clears every filter and the sort. */
  protected resetView(): void {
    this.show(DEFAULT_VIEW);
  }

  /** Shows another page of the mods table. */
  protected go(index: number): void {
    this.show({ page: index });
  }

  /** Changes the view, back on the first page unless the change names one, and writes it to the address. */
  private show(change: Partial<InventoryView>, replaceUrl = false): void {
    const next = { ...this.view(), page: 0, ...change };
    const view: InventoryView = next.sort ? next : { ...next, dir: 'asc' };
    this.view.set(view);
    if (this.routed()) {
      const address = this.router.parseUrl(this.router.url);
      address.queryParams = withView(address.queryParams, view);
      void this.router.navigateByUrl(address, { replaceUrl });
    }
  }

  /** Whether the current route is this server's, so its address holds the view of this page. */
  private routed(): boolean {
    return this.route.snapshot.paramMap.get('id') === this.id();
  }

  /** Approves the classification of the selected mod. */
  protected saveClassification(): void {
    const entry = this.selected();
    if (!entry || this.classifyForm.invalid) {
      this.classifyForm.markAllAsTouched();
      return;
    }
    const { classification, reason } = this.classifyForm.getRawValue();
    this.run('classify', this.api.classify(this.id(), entry.sha512, classification, reason.trim()), 'Classification saved.', () => {
      this.following = entry.sha512;
      this.closeClassify();
    });
  }

  private closeClassify(): void {
    const sha = this.selected()?.sha512;
    this.selected.set(null);
    this.focusRow(sha);
  }

  private focusRow(sha: string | undefined): void {
    afterNextRender(() => this.classifyButton(sha)?.focus(), { injector: this.injector });
  }

  private classifyButton(sha: string | undefined): HTMLButtonElement | undefined {
    return this.rowButton('data-sha', sha);
  }

  private rowButton(attribute: 'data-sha' | 'data-mark-sha', sha: string | undefined): HTMLButtonElement | undefined {
    const buttons = Array.from(this.host.nativeElement.querySelectorAll<HTMLButtonElement>(`button[${attribute}]`));
    return buttons.find((b) => b.getAttribute(attribute) === sha);
  }

  /** A new classification can move its row, also to another page under a status sort; unless focus went elsewhere, go with it. */
  private follow(sha: string): void {
    const active = document.activeElement;
    const index = this.filtered().findIndex((e) => e.sha512 === sha);
    if (index < 0 || (active !== document.body && active !== this.classifyButton(sha))) {
      return;
    }
    const page = Math.floor(index / MODS_PAGE_SIZE);
    if (page !== this.pageIndex()) {
      this.show({ page }, true);
    }
    this.focusRow(sha);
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
    this.loadFailure.set('');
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
        if (this.following) {
          this.follow(this.following);
          this.following = undefined;
        }
      },
      error: (failure: unknown) => {
        this.following = undefined;
        const unsettled = this.unsettled();
        if (unsettled) {
          this.settlePublication(unsettled, null);
        } else if (this.page()) {
          this.error.set(describeError(failure));
        } else {
          this.loadFailure.set(loadFailureCause(failure));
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
