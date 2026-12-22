import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { Observable, catchError, finalize, map, of, tap } from 'rxjs';

/** The authenticated administrator as reported by the server. */
export interface Session {
  readonly username: string;
  readonly role: 'ADMIN';
}

/**
 * What the server said about the session: still signed in, ended (401), signed in without the ADMIN role (403), or not known
 * because the check itself failed.
 */
export type SessionOutcome = 'signed-in' | 'signed-out' | 'denied' | 'unknown';

const SESSION_URL = '/ui/api/session';
const SIGN_IN_PATH = '/ui/login';

/**
 * Presentation-side view of the server session.
 *
 * The server owns authentication and authorization; this service only mirrors `GET /ui/api/session` so templates can render
 * the signed-in state, and it records when a refused write needs to be shown to the administrator.
 */
@Injectable({ providedIn: 'root' })
export class SessionService {
  private readonly http = inject(HttpClient);
  private readonly current = signal<Session | null>(null);
  private readonly refusedNow = signal(false);
  private checking = false;

  /** The signed-in administrator, or `null` when signed out. */
  readonly session = this.current.asReadonly();
  /** True while a session is known to exist. */
  readonly signedIn = computed(() => this.current() !== null);
  /** True after a write was refused although the session still exists; the shell shows an alert until the next navigation. */
  readonly refused = this.refusedNow.asReadonly();

  /**
   * Asks the server for the current session and reports what it said. A 401 or 403 ends the local session; any other failure
   * leaves it as it was.
   */
  probe(): Observable<SessionOutcome> {
    return this.http.get<Session>(SESSION_URL).pipe(
      tap((session) => this.current.set(session)),
      map((): SessionOutcome => 'signed-in'),
      catchError((error: unknown) => {
        const outcome = outcomeOf(error);
        if (outcome === 'signed-out' || outcome === 'denied') {
          this.current.set(null);
        }
        return of(outcome);
      }),
    );
  }

  /** Asks the server for the session; true when an administrator is signed in. */
  refresh(): Observable<boolean> {
    return this.probe().pipe(map((outcome) => outcome === 'signed-in'));
  }

  /**
   * Runs one session check for a batch of refused requests. A caller that arrives while the check runs is ignored, so only the
   * first caller receives the outcome and a batch causes at most one sign-in transition.
   *
   * @param settle Receives the outcome of the check.
   */
  checkOnce(settle: (outcome: SessionOutcome) => void): void {
    if (this.checking) {
      return;
    }
    this.checking = true;
    this.probe()
      .pipe(
        finalize(() => {
          this.checking = false;
        }),
      )
      .subscribe(settle);
  }

  /** Shows the refusal alert: a write was refused while the session still exists. */
  reportRefusal(): void {
    this.refusedNow.set(true);
  }

  /** Hides the refusal alert. */
  dismissRefusal(): void {
    this.refusedNow.set(false);
  }

  /** Forgets the local session after the server has ended it. */
  clear(): void {
    this.current.set(null);
    this.refusedNow.set(false);
  }
}

/**
 * True when an API request was redirected to the sign-in page, whatever status the page answered with. The server ends a session that
 * was revoked by the concurrency registry (a disabled account, a reset password) with a 302 to `/ui/login?expired`. The browser
 * follows it, and the page is not JSON, so the failure carries the sign-in URL as its final URL; a write may come back with a method
 * other than GET, so the status alone is not reliable. API calls are never sent to the sign-in page any other way.
 */
export function isSignInRedirect(error: unknown): boolean {
  return error instanceof HttpErrorResponse && new URL(error.url ?? '', document.baseURI).pathname === SIGN_IN_PATH;
}

function outcomeOf(error: unknown): SessionOutcome {
  if (!(error instanceof HttpErrorResponse)) {
    return 'unknown';
  }
  if (error.status === 401 || isSignInRedirect(error)) {
    return 'signed-out';
  }
  return error.status === 403 ? 'denied' : 'unknown';
}
