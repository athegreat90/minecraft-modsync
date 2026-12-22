import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { Router } from '@angular/router';
import { catchError, throwError } from 'rxjs';
import { forgetReturnTargets, rememberReturnTarget } from '../auth/return-target';
import { SessionOutcome, SessionService, isSignInRedirect } from '../auth/session';

const API_PREFIX = '/ui/api/';
const SESSION_PATH = '/ui/api/session';
const SSO_PREFIX = '/ui/api/sso/';

/**
 * Reacts to a refused request from a session the page still believed in.
 *
 * Only this application's own `/ui/api/` calls are considered, except the session check itself and the sign-in provider list. A
 * 401, a 403, or a sign-in redirect is not taken as proof of anything by itself: one session check confirms it. A confirmed end of
 * the session replaces the current history entry with sign-in and keeps the current page as the return target; a confirmed
 * non-administrator is sent to the denial notice; a session that still answers shows a refusal alert without any navigation. A
 * failed check changes nothing. The refused request itself is never repeated.
 */
export const unauthorizedInterceptor: HttpInterceptorFn = (request, next) => {
  const sessions = inject(SessionService);
  const router = inject(Router);

  const settle = (outcome: SessionOutcome, page: string, owner: string | null): void => {
    if (outcome === 'signed-out') {
      const target = rememberReturnTarget(page, owner);
      const queryParams = target === null ? { expired: '' } : { expired: '', returnUrl: target };
      // Replacing the entry keeps Back from returning to the protected page that has just been refused.
      void router.navigate(['/login'], { queryParams, replaceUrl: true });
    } else if (outcome === 'denied') {
      forgetReturnTargets();
      void router.navigate(['/login'], { queryParams: { denied: '' } });
    } else if (outcome === 'signed-in') {
      sessions.reportRefusal();
    }
  };

  return next(request).pipe(
    catchError((error: unknown) => {
      const refused = error instanceof HttpErrorResponse && (error.status === 401 || error.status === 403 || isSignInRedirect(error));
      if (refused && isSessionChecked(request.url) && sessions.signedIn()) {
        const owner = sessions.session()?.username ?? null;
        const page = router.url;
        sessions.checkOnce((outcome) => settle(outcome, page, owner));
      }
      return throwError(() => error);
    }),
  );
};

/** True for this application's own API calls, other than the session check and the sign-in provider list. */
function isSessionChecked(url: string): boolean {
  const target = new URL(url, document.baseURI);
  return (
    target.origin === window.location.origin &&
    target.pathname.startsWith(API_PREFIX) &&
    target.pathname !== SESSION_PATH &&
    !target.pathname.startsWith(SSO_PREFIX)
  );
}
