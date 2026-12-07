import { DestroyRef } from '@angular/core';
import { NEVER, Subject, defer } from 'rxjs';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { COMMAND_TIMEOUT_MS, CommandState, CommandStates } from './command-state';

function destroyRef() {
  const callbacks: (() => void)[] = [];
  const ref = { onDestroy: (callback: () => void) => void callbacks.push(callback) } as unknown as DestroyRef;
  return { ref, destroy: () => callbacks.forEach((c) => c()) };
}

describe('CommandState', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  const outcome = () => ({ next: vi.fn(), error: vi.fn() });

  it('is pending while the request runs and succeeds when it answers', () => {
    const state = new CommandState(destroyRef().ref);
    const request = new Subject<unknown>();
    const handlers = outcome();
    expect(state.status()).toBe('idle');
    expect(state.run(request, handlers)).toBe(true);
    expect(state.pending()).toBe(true);
    request.next({});
    expect(state.status()).toBe('success');
    expect(handlers.next).toHaveBeenCalledTimes(1);
  });

  it('ignores further runs while pending, so rapid clicks send one request', () => {
    const state = new CommandState(destroyRef().ref);
    let requests = 0;
    const request = defer(() => {
      requests++;
      return NEVER;
    });
    const results = [1, 2, 3].map(() => state.run(request, outcome()));
    expect(results).toEqual([true, false, false]);
    expect(requests).toBe(1);
  });

  it('can run again after a failure', () => {
    const state = new CommandState(destroyRef().ref);
    const request = new Subject<unknown>();
    const handlers = outcome();
    state.run(request, handlers);
    request.error(new Error('boom'));
    expect(state.status()).toBe('error');
    expect(handlers.error).toHaveBeenCalledTimes(1);
    expect(state.run(new Subject<unknown>(), outcome())).toBe(true);
  });

  it('fails with a timeout after 30 seconds and is released', () => {
    const state = new CommandState(destroyRef().ref);
    const handlers = outcome();
    state.run(NEVER, handlers);
    vi.advanceTimersByTime(COMMAND_TIMEOUT_MS - 1);
    expect(state.pending()).toBe(true);
    vi.advanceTimersByTime(1);
    expect(state.status()).toBe('error');
    expect(handlers.error).toHaveBeenCalledTimes(1);
    expect(state.pending()).toBe(false);
  });

  it('cancels the request and goes back to idle when the owner is destroyed', () => {
    const owner = destroyRef();
    const state = new CommandState(owner.ref);
    const request = new Subject<unknown>();
    const handlers = outcome();
    state.run(request, handlers);
    owner.destroy();
    expect(request.observed).toBe(false);
    expect(state.status()).toBe('idle');
    expect(handlers.next).not.toHaveBeenCalled();
  });
});

describe('CommandStates', () => {
  it('gives every key its own state and the same one again for the same key', () => {
    const states = new CommandStates(destroyRef().ref);
    const first = states.for('remove:a');
    first.run(new Subject<unknown>(), { next: vi.fn(), error: vi.fn() });
    expect(states.for('remove:a')).toBe(first);
    expect(states.for('remove:a').pending()).toBe(true);
    expect(states.for('remove:b').pending()).toBe(false);
  });
});
