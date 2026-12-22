import { inject } from '@angular/core';
import { CanActivateFn, Router, UrlTree } from '@angular/router';
import { map } from 'rxjs';
import { consumeReturnTarget, forgetReturnTargets, rememberReturnTarget, validateReturnTarget } from './return-target';
import { SessionOutcome, SessionService } from './session';

/**
 * Lets signed-in administrators through. The start page also opens the page that was asked for before sign-in, once; any other
 * page forgets a pending target. A confirmed end of the session sends the browser to sign-in with the requested page as its return
 * target, a confirmed non-administrator to the denial notice. A check that failed for another reason keeps the session and offers
 * a retry on the sign-in page, without rendering the protected page.
 */
export const sessionGuard: CanActivateFn = (_route, state) => {
  const sessions = inject(SessionService);
  const router = inject(Router);
  const requested: string = state.url ?? '/';

  const admit = (): true | UrlTree => {
    if (!isStartPage(requested)) {
      forgetReturnTargets();
      return true;
    }
    const target = consumeReturnTarget(sessions.session()?.username ?? null);
    return target === null ? true : router.parseUrl(target);
  };

  const signInTree = (outcome: SessionOutcome): UrlTree => {
    if (outcome === 'denied') {
      forgetReturnTargets();
      return router.createUrlTree(['/login'], { queryParams: { denied: '' } });
    }
    if (outcome === 'unknown') {
      // The pending target is left alone: the retry link reopens the requested page, and the sign-in page does not store it.
      const page = validateReturnTarget(requested);
      return router.createUrlTree(['/login'], { queryParams: page === null ? { unavailable: '' } : { unavailable: '', returnUrl: page } });
    }
    const target = rememberReturnTarget(requested, null);
    return router.createUrlTree(['/login'], { queryParams: target === null ? {} : { returnUrl: target } });
  };

  if (sessions.signedIn()) {
    return admit();
  }
  return sessions.probe().pipe(map((outcome) => (outcome === 'signed-in' ? admit() : signInTree(outcome))));
};

/** True for the start page, with or without a query or fragment. */
function isStartPage(url: string): boolean {
  const path = url.split(/[?#]/, 1)[0];
  return path === '' || path === '/';
}
