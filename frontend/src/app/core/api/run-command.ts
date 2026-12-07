import { WritableSignal } from '@angular/core';
import { Observable } from 'rxjs';
import { describeError } from './admin-api';
import { CommandState } from './command-state';

/** The two messages a page shows about the last command it ran. */
export interface CommandFeedback {
  readonly error: WritableSignal<string>;
  readonly notice: WritableSignal<string>;
}

/**
 * Runs a server command and reports its outcome on the page.
 *
 * Clears the previous messages first. On success it shows `success` and calls `afterSuccess` (usually a reload); on failure it
 * shows a message that is safe for an administrator and does not call `afterSuccess`. With a `state`, the call is ignored while
 * that state is pending (and the messages are kept), and the state follows the command, including its timeout.
 */
export function runCommand(
  command: Observable<unknown>,
  feedback: CommandFeedback,
  success: string,
  afterSuccess: () => void,
  state: CommandState | null = null,
): void {
  if (state?.pending()) {
    return;
  }
  feedback.error.set('');
  feedback.notice.set('');
  const outcome = {
    next: () => {
      feedback.notice.set(success);
      afterSuccess();
    },
    error: (failure: unknown) => feedback.error.set(describeError(failure)),
  };
  if (state) {
    state.run(command, outcome);
  } else {
    command.subscribe(outcome);
  }
}
