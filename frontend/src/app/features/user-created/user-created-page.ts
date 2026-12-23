import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, Injector, OnInit, afterNextRender, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, Router } from '@angular/router';
import { Observable, Subscription } from 'rxjs';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { CLASSIFICATIONS, Classification, UserCreatedFilter, UserCreatedMod } from '../../core/api/models';
import { CommandStates } from '../../core/api/command-state';
import { runCommand } from '../../core/api/run-command';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import { LabelPipe, TimestampPipe } from '../../shared/format/format';

const PAGE_SIZE = 50;

/** Searches and maintains the registry of the administrator's own mods. */
@Component({
  selector: 'ms-user-created-page',
  imports: [ReactiveFormsModule, TimestampPipe, LabelPipe, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './user-created-page.html',
})
export class UserCreatedPage implements OnInit {
  private readonly api = inject(AdminApi);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);

  private pending?: Subscription;
  /** Progress of each action and each row. */
  protected readonly commands = new CommandStates(this.destroyRef);
  /** True while a search or page of the list is on its way. */
  protected readonly searching = signal(false);

  protected readonly pageSize = PAGE_SIZE;
  protected readonly classifications = CLASSIFICATIONS;
  protected readonly mods = signal<readonly UserCreatedMod[] | null>(null);
  protected readonly serverNames = signal<ReadonlyMap<string, string>>(new Map());
  protected readonly pageIndex = signal(0);
  protected readonly editing = signal<UserCreatedMod | null>(null);
  protected readonly removing = signal<number | null>(null);
  protected readonly error = signal('');
  protected readonly notice = signal('');
  protected readonly filter = new FormGroup({
    q: new FormControl('', { nonNullable: true }),
    enabled: new FormControl<UserCreatedFilter['enabled']>('', { nonNullable: true }),
    sort: new FormControl<UserCreatedFilter['sort']>('name', { nonNullable: true }),
  });
  protected readonly editForm = new FormGroup({
    displayName: new FormControl('', { nonNullable: true, validators: [Validators.required, Validators.maxLength(200)] }),
    classification: new FormControl<Exclude<Classification, 'UNKNOWN'> | ''>('', { nonNullable: true }),
    sourceRepository: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(500)] }),
    notes: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(1000)] }),
  });

  ngOnInit(): void {
    const params = this.route.snapshot.queryParamMap;
    const enabled = params.get('enabled');
    this.filter.setValue({
      q: params.get('q') ?? '',
      enabled: enabled === 'true' || enabled === 'false' ? enabled : '',
      sort: params.get('sort') === 'updated' ? 'updated' : 'name',
    });
    // Server names only label the rows; without them the id is shown.
    this.api.overview().subscribe({
      next: (rows) => this.serverNames.set(new Map(rows.map((r) => [r.info.id, r.info.name]))),
      error: () => undefined,
    });
    const requested = Number.parseInt(params.get('page') ?? '', 10);
    this.load(Number.isInteger(requested) && requested > 0 ? requested : 0);
    const edit = Number.parseInt(params.get('edit') ?? '', 10);
    if (Number.isInteger(edit) && edit > 0) {
      // Opening the panel schedules a focus, which needs the page to still exist when the answer arrives.
      this.api.userCreatedMod(edit).pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
        next: (mod) => this.edit(mod),
        error: (failure: unknown) => this.error.set(describeError(failure)),
      });
    }
  }

  protected search(): void {
    this.load(0);
  }

  protected go(page: number): void {
    this.load(page);
  }

  protected scope(mod: UserCreatedMod): string {
    return mod.serverId === null ? 'Every server' : (this.serverNames().get(mod.serverId) ?? mod.serverId);
  }

  protected edit(mod: UserCreatedMod): void {
    this.editing.set(mod);
    this.editForm.setValue({
      displayName: mod.displayName,
      classification: mod.classification && mod.classification !== 'UNKNOWN' ? mod.classification : '',
      sourceRepository: mod.sourceRepository ?? '',
      notes: mod.notes ?? '',
    });
    afterNextRender(() => this.host.nativeElement.querySelector<HTMLElement>('#edit-name')?.focus(), { injector: this.injector });
  }

  /** Closes the edit panel unsaved and returns focus to that registration's Edit button, or to the search when it is not listed. */
  protected closeEdit(): void {
    const id = this.editing()?.id;
    this.editing.set(null);
    afterNextRender(
      () => {
        const host = this.host.nativeElement;
        (host.querySelector<HTMLElement>(`button[data-edit="${id}"]`) ?? host.querySelector<HTMLElement>('#mods-q'))?.focus();
      },
      { injector: this.injector },
    );
  }

  protected save(): void {
    const mod = this.editing();
    if (!mod || this.editForm.invalid) {
      this.editForm.markAllAsTouched();
      return;
    }
    const value = this.editForm.getRawValue();
    this.run(
      'save',
      this.api.updateUserCreated(mod.id, {
        displayName: value.displayName.trim(),
        classification: value.classification || 'UNKNOWN',
        sourceRepository: value.sourceRepository.trim(),
        notes: value.notes.trim(),
      }),
      'Registration saved.',
    );
  }

  protected disable(mod: UserCreatedMod): void {
    this.run('disable:' + mod.id, this.api.disableUserCreated(mod.id), 'Registration disabled.');
  }

  protected enable(mod: UserCreatedMod): void {
    this.run('enable:' + mod.id, this.api.updateUserCreated(mod.id, { enabled: true }), 'Registration enabled.');
  }

  protected remove(mod: UserCreatedMod): void {
    this.run('remove:' + mod.id, this.api.removeUserCreated(mod.id), 'Registration removed.');
  }

  private run(key: string, command: Observable<unknown>, success: string): void {
    runCommand(
      command,
      { error: this.error, notice: this.notice },
      success,
      () => {
        this.editing.set(null);
        this.removing.set(null);
        this.load(this.pageIndex());
      },
      this.commands.for(key),
    );
  }

  private load(page: number): void {
    const filter = this.filter.getRawValue();
    this.pageIndex.set(page);
    // Replace the history entry so paging and searching do not flood the Back button; defaults stay out of the URL.
    void this.router.navigate([], {
      relativeTo: this.route,
      queryParams: { q: filter.q || null, enabled: filter.enabled || null, sort: filter.sort === 'name' ? null : filter.sort, page: page || null },
      replaceUrl: true,
    });
    // A slower, older answer must not replace the newest one, and an old failure is no longer true.
    this.pending?.unsubscribe();
    this.error.set('');
    this.searching.set(true);
    this.pending = this.api.userCreated({ ...filter, page }).subscribe({
      next: (mods) => {
        this.mods.set(mods);
        this.searching.set(false);
      },
      error: (failure: unknown) => {
        this.error.set(describeError(failure));
        this.searching.set(false);
      },
    });
  }
}
