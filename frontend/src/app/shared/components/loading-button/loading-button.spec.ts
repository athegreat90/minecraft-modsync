import { Component, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { describe, expect, it } from 'vitest';
import { LoadingButton } from './loading-button';

@Component({
  imports: [LoadingButton],
  template: `<button class="btn" msLoading msLoadingLabel="Saving…" [msPending]="pending()" [disabled]="blocked()">Save</button>`,
})
class Host {
  readonly pending = signal(false);
  readonly blocked = signal(false);
}

function setup() {
  const fixture = TestBed.createComponent(Host);
  fixture.detectChanges();
  const button = fixture.nativeElement.querySelector('button') as HTMLButtonElement;
  return { fixture, button, host: fixture.componentInstance };
}

describe('LoadingButton', () => {
  it('is enabled and not busy when idle', () => {
    const { button } = setup();
    expect(button.disabled).toBe(false);
    expect(button.getAttribute('aria-busy')).toBeNull();
  });

  it('is disabled and busy while pending, and shows the spinner with the pending label', () => {
    const { fixture, button, host } = setup();
    host.pending.set(true);
    fixture.detectChanges();
    expect(button.disabled).toBe(true);
    expect(button.getAttribute('aria-busy')).toBe('true');
    expect(button.querySelector('.spinner-border')?.getAttribute('aria-hidden')).toBe('true');
    expect(button.textContent).toContain('Saving…');
  });

  it('keeps both labels in the layout so the size cannot change', () => {
    const { fixture, button, host } = setup();
    expect(button.textContent).toContain('Save');
    expect(button.textContent).toContain('Saving…');
    host.pending.set(true);
    fixture.detectChanges();
    expect(button.textContent).toContain('Save');
  });

  it('stays disabled for the caller own reason', () => {
    const { fixture, button, host } = setup();
    host.blocked.set(true);
    fixture.detectChanges();
    expect(button.disabled).toBe(true);
  });
});
