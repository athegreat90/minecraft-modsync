import { ChangeDetectionStrategy, Component, computed, inject, input, signal } from '@angular/core';
import { Observable } from 'rxjs';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { Advice, Suggestions } from '../../core/api/models';

interface Lookup {
  readonly sha512: string;
  readonly busy: boolean;
  readonly error: string;
  readonly found: Suggestions | null;
  readonly advice: Advice | null;
}

/** Likely Modrinth projects of one unidentified file, and Claude's pick among them on request. Hints only. */
@Component({
  selector: 'ms-suggestions',
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './suggestions.html',
})
export class SuggestionsPanel {
  private readonly api = inject(AdminApi);

  readonly serverId = input.required<string>();
  readonly sha512 = input.required<string>();

  private readonly lookup = signal<Lookup | null>(null);
  /** State of the file shown now; results of another file never show. */
  protected readonly state = computed(() => {
    const current = this.lookup();
    return current?.sha512 === this.sha512() ? current : null;
  });

  protected search(): void {
    this.request(this.api.suggestions(this.serverId(), this.sha512()), { found: null, advice: null }, (found) => ({ found }));
  }

  /** Asking searches again, so the pick can be a project the shown list lacks. */
  protected lists(found: Suggestions, slug: string): boolean {
    return found.candidates.some((c) => c.slug === slug);
  }

  protected ask(): void {
    this.request(this.api.advise(this.serverId(), this.sha512()), { advice: null }, (advice) => ({ advice }));
  }

  private request<T>(call: Observable<T>, reset: Partial<Lookup>, result: (value: T) => Partial<Lookup>): void {
    const sha512 = this.sha512();
    const previous = this.state() ?? { sha512, busy: false, error: '', found: null, advice: null };
    this.lookup.set({ ...previous, ...reset, busy: true, error: '' });
    const finish = (change: Partial<Lookup>) => {
      const current = this.lookup();
      if (current?.sha512 === sha512) {
        this.lookup.set({ ...current, ...change, busy: false });
      }
    };
    call.subscribe({
      next: (value) => finish(result(value)),
      error: (failure: unknown) => finish({ error: describeError(failure) }),
    });
  }
}
