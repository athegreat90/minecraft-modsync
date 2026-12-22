import { AfterViewInit, ChangeDetectionStrategy, Component, ElementRef, OnInit, inject, signal, viewChild } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { AdminApi } from '../../core/api/admin-api';
import { readXsrfToken } from '../../core/auth/csrf';
import { forgetReturnTargets, rememberLoginReturnTarget, validateReturnTarget } from '../../core/auth/return-target';
import { LoadingButton } from '../../shared/components/loading-button/loading-button';
import { ThemeSwitcher } from '../../shared/components/theme-switcher/theme-switcher';

/** Display names of the sign-in providers the server may offer. */
const PROVIDER_NAMES: Readonly<Record<string, string>> = { google: 'Google', github: 'GitHub' };
/** Markers of a failed attempt: the pending return target stays for the retry. */
const RETRY_MARKERS = ['error', 'csrf', 'sso'] as const;

/** A message above the form; failures are announced assertively, informational messages politely. */
interface Notice {
  readonly text: string;
  readonly role: 'alert' | 'status';
}

/**
 * Sign-in page.
 *
 * Local credentials are posted as a plain HTML form to the server /login endpoint, and provider buttons are plain links to
 * the server authorization endpoints, so credentials and provider secrets are never handled by script.
 */
@Component({
  selector: 'ms-login',
  imports: [ThemeSwitcher, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './login.html',
})
export class Login implements OnInit, AfterViewInit {
  private readonly route = inject(ActivatedRoute);
  private readonly api = inject(AdminApi);
  private readonly noticeAlert = viewChild<ElementRef<HTMLElement>>('noticeAlert');

  /** True from the Sign in click until the browser leaves the page (reset when the page is restored from the back/forward cache). */
  protected readonly submitting = signal(false);
  /** Value for the hidden `_csrf` form field. */
  protected readonly csrf = signal(readXsrfToken(document.cookie));
  /** Message derived from the `error`, `logout`, `expired`, `denied`, `unavailable`, `csrf` and `sso` markers the server sets. */
  protected readonly notice = signal<Notice | null>(this.describe());
  /** Where the Try again link of an unavailable session check leads, or `null` when there is no such link. */
  protected readonly retryHref = this.describeRetry();
  /** Providers offered next to the password form. */
  protected readonly providers = signal<readonly { id: string; name: string }[]>([]);

  ngOnInit(): void {
    this.applyReturnTarget();
    this.api.providers().subscribe({
      next: (view) => {
        this.providers.set(view.providers.map((id) => ({ id, name: PROVIDER_NAMES[id] ?? id })));
        this.refreshCsrf();
      },
      error: () => {
        this.providers.set([]);
        this.refreshCsrf();
      },
    });
  }

  /** Moves focus to the notice so the reason for the page is announced; the server sets the XSRF cookie on this request. */
  ngAfterViewInit(): void {
    this.noticeAlert()?.nativeElement.focus();
  }

  /**
   * Keeps the return target the address carries, and only that. A plain visit, a denial and an invalid or repeated target clear the
   * pending one. A failed attempt keeps it for the retry. A session that ended in this tab and an unavailable check leave the stored
   * target untouched, so its owner binding survives; the query cannot arm it again as an anonymous target.
   */
  private applyReturnTarget(): void {
    const params = this.route.snapshot.queryParamMap;
    const returnUrls = params.getAll('returnUrl');
    if (params.has('logout') || params.has('denied')) {
      forgetReturnTargets();
      return;
    }
    if (params.has('expired') || params.has('unavailable')) {
      return;
    }
    if (returnUrls.length === 1) {
      const fragment = this.route.snapshot.fragment;
      rememberLoginReturnTarget(fragment ? `${returnUrls[0]}#${fragment}` : returnUrls[0]);
      return;
    }
    if (returnUrls.length > 1 || !RETRY_MARKERS.some((marker) => params.has(marker))) {
      forgetReturnTargets();
    }
  }

  /**
   * Removes `returnUrl` from the address bar and history when a sign-in is submitted or a provider link is followed. The target is
   * already kept for this tab, so Back or a reload cannot arm it again from the history entry.
   */
  protected scrubReturnUrl(): void {
    const address = new URL(window.location.href);
    const parts = address.search.slice(1).split('&').filter((part) => part !== '');
    // Each raw part is parsed alone, so an encoded key such as `%72eturnUrl` matches as well as the literal name.
    const kept = parts.filter((part) => !new URLSearchParams(part).has('returnUrl'));
    if (kept.length === parts.length) {
      return;
    }
    // The other parts are kept verbatim, so a bare marker such as `error` is not rewritten as `error=`.
    address.search = kept.join('&');
    window.history.replaceState(window.history.state, '', address);
  }

  /**
   * Reads the XSRF cookie again. After an in-app transition from a refused request both cookies can be gone, and the sign-in form
   * must carry the token the server issues on the request above.
   */
  private refreshCsrf(): void {
    this.csrf.set(readXsrfToken(document.cookie));
  }

  private describeRetry(): string | null {
    const params = this.route.snapshot.queryParamMap;
    if (!params.has('unavailable')) {
      return null;
    }
    const page = validateReturnTarget(params.get('returnUrl'));
    return page === null ? '/ui/' : `/ui${page}`;
  }

  private describe(): Notice | null {
    const params = this.route.snapshot.queryParamMap;
    if (params.has('sso')) {
      return { text: 'That account could not be signed in. Sign in with your password, then link Google or GitHub from your account page.', role: 'alert' };
    }
    if (params.has('error')) {
      return { text: 'Sign-in failed. Check your username and password.', role: 'alert' };
    }
    if (params.has('denied')) {
      return { text: 'This account is not an administrator. Sign in with an administrator account.', role: 'alert' };
    }
    if (params.has('csrf')) {
      return { text: 'The page was out of date. Please sign in again.', role: 'alert' };
    }
    if (params.has('expired')) {
      return { text: 'Your session expired. Please sign in again.', role: 'status' };
    }
    if (params.has('unavailable')) {
      return { text: 'Your session could not be checked, so the page was not opened. Try again.', role: 'alert' };
    }
    if (params.has('logout')) {
      return { text: 'You have been signed out.', role: 'status' };
    }
    return null;
  }
}
