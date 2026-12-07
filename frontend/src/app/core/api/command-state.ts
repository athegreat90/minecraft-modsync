import { DestroyRef, computed, signal } from '@angular/core';
import { Observable, Subscription, finalize, timeout } from 'rxjs';

/** How long a command may take before it counts as failed. */
export const COMMAND_TIMEOUT_MS = 30_000;

/** Where one command is in its life. */
export type CommandStatus = 'idle' | 'pending' | 'success' | 'error';

/** Callbacks for the two outcomes of a command. */
export interface CommandOutcome<T = unknown> {
  readonly next: (value: T) => void;
  readonly error: (failure: unknown) => void;
}

/**
 * The progress of one command (one button, or one row of a table).
 *
 * It refuses to start while it is pending, gives up after `COMMAND_TIMEOUT_MS`, and always leaves `pending` again: on
 * success, failure, timeout and when the owner is destroyed. There is no retry, because the commands change data.
 */
export class CommandState {
  private subscription?: Subscription;
  /** `idle` until the first run, then the outcome of the latest one. */
  readonly status = signal<CommandStatus>('idle');
  /** True while a request is on its way. */
  readonly pending = computed(() => this.status() === 'pending');

  constructor(destroyed: DestroyRef) {
    destroyed.onDestroy(() => this.subscription?.unsubscribe());
  }

  /** Starts the command unless one is already running; returns false when the call was ignored. */
  run<T>(command: Observable<T>, outcome: CommandOutcome<T>): boolean {
    if (this.pending()) {
      return false;
    }
    this.status.set('pending');
    this.subscription = command
      .pipe(
        timeout(COMMAND_TIMEOUT_MS),
        finalize(() => this.pending() && this.status.set('idle')),
      )
      .subscribe({
        next: (value) => {
          this.status.set('success');
          outcome.next(value);
        },
        error: (failure: unknown) => {
          this.status.set('error');
          outcome.error(failure);
        },
      });
    return true;
  }
}

/** One `CommandState` per key, so rows and actions of a page never share a pending flag. */
export class CommandStates {
  private readonly states = new Map<string, CommandState>();

  constructor(private readonly destroyed: DestroyRef) {}

  /** The state of one action or row, created on first use. */
  for(key: string): CommandState {
    let state = this.states.get(key);
    if (!state) {
      state = new CommandState(this.destroyed);
      this.states.set(key, state);
    }
    return state;
  }
}
