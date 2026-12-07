import { ChangeDetectionStrategy, Component, input } from '@angular/core';

/**
 * Turns a native `<button>` into a loading button: `<button msLoading [msLoadingLabel]="'Saving…'" [msPending]="state.pending()">`.
 *
 * The button keeps native `disabled` semantics (it is disabled while pending, and `[disabled]` still works), shows a Bootstrap
 * spinner and the pending label, and sets `aria-busy`. The pending label is only drawn (invisibly, by CSS) to reserve its width, so the size never changes and the accessible name stays the idle label until the action runs.
 */
@Component({
  // An attribute selector on a native <button> keeps its classes, type and disabled semantics, which an element wrapper would not.
  // eslint-disable-next-line @angular-eslint/component-selector
  selector: 'button[msLoading]',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { '[disabled]': 'disabled() || msPending()', '[attr.aria-busy]': 'msPending() ? "true" : null' },
  template: `
    <span class="ms-loading-stack" [attr.data-pending]="msLoadingLabel()">
      <span [class.ms-loading-off]="msPending()"><ng-content /></span>
      @if (msPending()) {
        <span><span class="spinner-border spinner-border-sm me-2" aria-hidden="true"></span>{{ msLoadingLabel() }}</span>
      }
    </span>
  `,
})
export class LoadingButton {
  /** True while the action runs. */
  readonly msPending = input(false);
  /** What the button says while pending, for example "Saving…". */
  readonly msLoadingLabel = input.required<string>();
  /** The native `disabled` attribute, which this component takes over so both reasons to disable can combine. */
  readonly disabled = input(false);
}
