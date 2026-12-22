import {
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  effect,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { NavigationStart, Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { filter } from 'rxjs';
import { readXsrfToken } from '../../core/auth/csrf';
import { forgetReturnTargets } from '../../core/auth/return-target';
import { SessionService } from '../../core/auth/session';
import { LoadingButton } from '../components/loading-button/loading-button';
import { ThemeSwitcher } from '../components/theme-switcher/theme-switcher';

/** Authenticated page frame: top bar, navigation drawer below `lg`, sidebar from `lg` up. */
@Component({
  selector: 'ms-shell',
  imports: [RouterLink, RouterLinkActive, RouterOutlet, ThemeSwitcher, LoadingButton],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './shell.html',
})
export class Shell {
  /** True from the Sign out click until the browser leaves the page (reset when the page is restored from the back/forward cache). */
  protected readonly signingOut = signal(false);
  protected readonly sessions = inject(SessionService);
  /** Value for the sign-out form's hidden `_csrf` field. */
  protected readonly csrf = readXsrfToken(document.cookie);
  /** Whether the navigation drawer is open (compact screens only). */
  protected readonly drawerOpen = signal(false);
  private readonly refusalAlert = viewChild<ElementRef<HTMLElement>>('refusalAlert');
  private readonly injector = inject(Injector);

  constructor() {
    inject(Router)
      .events.pipe(
        filter((event) => event instanceof NavigationStart),
        takeUntilDestroyed(),
      )
      .subscribe(() => this.sessions.dismissRefusal());
    effect(() => {
      if (this.sessions.refused()) {
        afterNextRender(() => this.refusalAlert()?.nativeElement.focus(), { injector: this.injector });
      }
    });
  }

  /** Opens or closes the drawer. */
  protected toggleDrawer(): void {
    this.drawerOpen.update((open) => !open);
  }

  /** Closes the drawer, used after navigating. */
  protected closeDrawer(): void {
    this.drawerOpen.set(false);
  }

  /** Starts a sign-out; a pending return target is forgotten so the next account never lands on this tab's page. */
  protected signOut(): void {
    forgetReturnTargets();
    this.signingOut.set(true);
  }

  /** Hides the refusal alert. */
  protected dismissRefusal(): void {
    this.sessions.dismissRefusal();
  }

  /** Reloads the current page, a read-only request that never repeats the refused write. */
  protected reloadPage(): void {
    document.location.reload();
  }
}
