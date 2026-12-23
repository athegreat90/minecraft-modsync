import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, Injector, OnChanges, afterNextRender, computed, inject, input, output, signal } from '@angular/core';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { CommandState } from '../../core/api/command-state';
import { CLASSIFICATIONS, Classification, EntryRow } from '../../core/api/models';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import { LabelPipe } from '../../shared/format/format';

const NAME_LIMIT = 200;

/** Registers one scanned file, or several at once, as the administrator's own mods. */
@Component({
  selector: 'ms-mark-panel',
  imports: [ReactiveFormsModule, LabelPipe, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './mark-panel.html',
})
export class MarkPanel implements OnChanges {
  private readonly api = inject(AdminApi);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly injector = inject(Injector);

  readonly serverId = input.required<string>();
  readonly loader = input.required<string>();
  readonly files = input.required<readonly EntryRow[]>();
  /** Emits the message to show once the registration request succeeded. */
  readonly saved = output<string>();
  readonly cancelled = output<void>();

  protected readonly classifications = CLASSIFICATIONS;
  protected readonly single = computed(() => (this.files().length === 1 ? this.files()[0] : null));
  protected readonly error = signal('');
  /** Progress of the registration request. */
  protected readonly command = new CommandState(inject(DestroyRef));
  protected readonly unconfirmed = signal(false);
  protected readonly form = new FormGroup({
    displayName: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(NAME_LIMIT)] }),
    scope: new FormControl<'server' | 'global'>('server', { nonNullable: true }),
    classification: new FormControl<Exclude<Classification, 'UNKNOWN'> | ''>('', { nonNullable: true }),
    sourceRepository: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(500)] }),
    notes: new FormControl('', { nonNullable: true, validators: [Validators.maxLength(1000)] }),
    confirmed: new FormControl(false, { nonNullable: true }),
  });

  /** The panel is reused when another file is chosen: nothing typed for the previous one may carry over. */
  ngOnChanges(): void {
    this.form.reset();
    this.error.set('');
    this.unconfirmed.set(false);
    // Display name for one file, otherwise Applies to: whichever comes first once the new choice is rendered.
    afterNextRender(() => this.host.nativeElement.querySelector<HTMLElement>('#mine-name, #mine-scope')?.focus(), { injector: this.injector });
  }

  protected register(): void {
    const value = this.form.getRawValue();
    const file = this.single();
    this.unconfirmed.set(!file && !value.confirmed);
    if (this.form.invalid || this.unconfirmed()) {
      this.form.markAllAsTouched();
      return;
    }
    this.error.set('');
    const shared = {
      serverId: this.serverId(),
      global: value.scope === 'global',
      ...(value.classification ? { classification: value.classification } : {}),
    };
    const failed = (failure: unknown) => this.error.set(describeError(failure));
    if (file) {
      const source = value.sourceRepository.trim();
      const notes = value.notes.trim();
      this.command.run(
        this.api.registerUserCreated({
          ...shared,
          sha512: file.sha512,
          displayName: value.displayName.trim() || this.defaultName(file),
          ...(source ? { sourceRepository: source } : {}),
          ...(notes ? { notes } : {}),
        }),
        { next: () => this.saved.emit('Registered as user-created.'), error: failed },
      );
      return;
    }
    const files = this.files();
    this.command.run(
      this.api.bulkRegisterUserCreated({ ...shared, files: files.map((f) => ({ sha512: f.sha512, displayName: this.defaultName(f) })) }),
      {
        next: (result) => {
          const refused = result.failures.map((f) => ` ${files.find((x) => x.sha512 === f.sha512)?.fileName ?? f.sha512}: ${f.reason}`);
          this.saved.emit(`Registered ${result.registered} of ${files.length} files.${refused.join(';')}`);
        },
        error: failed,
      },
    );
  }

  protected defaultName(file: EntryRow): string {
    return (file.modIds[0] ?? file.fileName).slice(0, NAME_LIMIT);
  }
}
