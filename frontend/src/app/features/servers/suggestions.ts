import { HttpErrorResponse } from '@angular/common/http';
import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, input, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Observable, timeout } from 'rxjs';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { COMMAND_TIMEOUT_MS } from '../../core/api/command-state';
import { Advice, Suggestions } from '../../core/api/models';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';

interface Lookup {
  readonly sha512: string;
  readonly busy: boolean;
  /** Which button started the running request. */
  readonly kind: 'search' | 'ask';
  readonly error: string;
  readonly found: Suggestions | null;
  readonly advice: Advice | null;
}

/** Likely projects of one unidentified file, and Claude's pick among them on request. Hints only. */
@Component({
  selector: 'ms-suggestions',
  imports: [LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './suggestions.html',
})
export class SuggestionsPanel {
  private readonly api = inject(AdminApi);
  private readonly destroyRef = inject(DestroyRef);

  readonly serverId = input.required<string>();
  readonly sha512 = input.required<string>();
  /** Names the file in a failed search. */
  readonly fileName = input('this file');

  private readonly lookup = signal<Lookup | null>(null);
  /** State of the file shown now; results of another file never show. */
  protected readonly state = computed(() => {
    const current = this.lookup();
    return current?.sha512 === this.sha512() ? current : null;
  });

  protected search(): void {
    this.request('search', this.api.suggestions(this.serverId(), this.sha512()), { found: null, advice: null }, (found) => ({ found }));
  }

  /** Asking searches again, so the pick can be a project the shown list lacks. */
  protected lists(found: Suggestions, slug: string): boolean {
    return found.candidates.some((c) => c.slug === slug);
  }

  /** Official page of a pick the shown list lacks. */
  protected page(slug: string): string {
    const [first, rest] = slug.split(':', 2);
    return first === 'curseforge' ? `https://www.curseforge.com/minecraft/mc-mods/${encodeURIComponent(rest)}` : `https://modrinth.com/mod/${slug}`;
  }

  protected ask(): void {
    this.request('ask', this.api.advise(this.serverId(), this.sha512()), { advice: null }, (advice) => ({ advice }));
  }

  private request<T>(kind: Lookup['kind'], call: Observable<T>, reset: Partial<Lookup>, result: (value: T) => Partial<Lookup>): void {
    const sha512 = this.sha512();
    const previous = this.state() ?? { sha512, busy: false, kind, error: '', found: null, advice: null };
    this.lookup.set({ ...previous, ...reset, busy: true, kind, error: '' });
    const finish = (change: Partial<Lookup>) => {
      const current = this.lookup();
      if (current?.sha512 === sha512) {
        this.lookup.set({ ...current, ...change, busy: false });
      }
    };
    call.pipe(timeout(COMMAND_TIMEOUT_MS), takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (value) => finish(result(value)),
      error: (failure: unknown) => finish({ error: kind === 'search' ? this.searchFailure(failure) : describeError(failure) }),
    });
  }

  /** A search error names the file and the provider search; without a reason from the server it also says what else to try. */
  private searchFailure(failure: unknown): string {
    const explained = failure instanceof HttpErrorResponse && typeof failure.error?.message === 'string';
    const retry = explained ? '' : ' Reload the page if it keeps failing.';
    return `Provider search for ${this.fileName()} failed. ${describeError(failure)}${retry}`;
  }
}
