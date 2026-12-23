import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectionStrategy, Component, ElementRef, afterNextRender, input, output, viewChild } from '@angular/core';
import { isSignInRedirect } from '../../core/auth/session';
import { ManualPreview, Problem, ServerPage } from '../../core/api/models';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import { LabelPipe } from '../../shared/format/format';

/** What became of a publication whose answer was lost, as far as the server state tells. */
export type PublicationOutcome = 'published' | 'unpublished' | 'unknown';

/** True when the server refused the account or the session, so the request never reached the publication. */
export function accessRefused(failure: unknown): boolean {
  return failure instanceof HttpErrorResponse && (failure.status === 401 || failure.status === 403 || isSignInRedirect(failure));
}

/** The codes with which the application refuses a publication, each with the status it sends it with. A 504 is never definitive. */
const REFUSAL_STATUS: Readonly<Record<string, number>> = {
  INVALID_REQUEST: 400,
  NO_INVENTORY: 409,
  PREVIEW_STALE: 409,
  PUBLICATION_BLOCKED: 409,
  PROVIDER_RATE_LIMITED: 429,
  PROVIDER_ERROR: 502,
  PROVIDER_NOT_FOUND: 502,
  PROVIDER_UNAVAILABLE: 503,
};

/**
 * True when the server itself answered that it published nothing. Anything else, such as a lost connection, a timeout or a proxy
 * failure whatever its body says, leaves the outcome open.
 */
export function publicationRefused(failure: unknown): boolean {
  if (!(failure instanceof HttpErrorResponse)) {
    return false;
  }
  const code = (failure.error as Partial<Problem> | null)?.code;
  return typeof code === 'string' && REFUSAL_STATUS[code] === failure.status;
}

/**
 * Reads what became of a preview from the server page. A higher revision alone proves nothing, because someone else may have
 * published it: the history has to name this revision, this scan, this preview and an administrator.
 */
export function outcomeOf(preview: ManualPreview, page: ServerPage): PublicationOutcome {
  if (page.info.id !== preview.serverId) {
    return 'unknown';
  }
  const detail = `Published manually (preview ${preview.previewId})`;
  if (page.history.some((h) => h.outcome === 'PUBLISHED' && h.revision === preview.revision && h.scanId === preview.scanId && h.detail === detail && !h.actor.startsWith('system:'))) {
    return 'published';
  }
  return (page.manifestRevision ?? 0) < preview.revision ? 'unpublished' : 'unknown';
}

/** The next manifest revision before it is published: target, blockers, every file with its hash, and the confirmation. */
@Component({
  selector: 'ms-manual-publication',
  imports: [LabelPipe, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './manual-publication.html',
})
export class ManualPublicationPanel {
  private readonly heading = viewChild.required<ElementRef<HTMLElement>>('heading');

  readonly preview = input.required<ManualPreview>();
  /** True while the confirmed preview is being published. */
  readonly pending = input(false);
  readonly confirmed = output<void>();
  readonly cancelled = output<void>();

  constructor() {
    afterNextRender(() => this.heading().nativeElement.focus());
  }
}
