import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import axe from 'axe-core';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { THEMES } from '../../core/theme/theme.model';
import { ThemeService } from '../../core/theme/theme.service';
import { Overview } from '../dashboard/overview';
import { ServerPageView } from '../servers/server-page';
import { UserCreatedPage } from './user-created-page';

let http: HttpTestingController;

beforeEach(() => {
  Element.prototype.scrollIntoView = vi.fn();
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])] });
  http = TestBed.inject(HttpTestingController);
});

const info = { id: 's1', name: 'Survival', minecraftVersion: '1.21.1', loader: 'neoforge', loaderVersion: null, inventoryAt: '2026-12-01', publishedRevision: 1, inventoryStale: false };

function entry(name: string, modIds: string[], userCreated: object | null = null) {
  return { fileName: `${name}.jar`, sha512: `sha-${name}`, shortHash: `h-${name}`, classification: null, modIds, modVersion: '1.0', userCreated };
}

const mod = {
  id: 7, serverId: 's1', identityKey: 'k', loader: 'neoforge', modIds: ['drill'], displayName: 'Drill cart', sourceRepository: null,
  classification: 'BOTH_REQUIRED', enabled: true, lastSeenVersion: '1.0', lastSeenSha512: 'sha', lastSeenAt: '2026-12-01T10:00:00Z',
  notes: null, createdBy: 'admin', updatedBy: 'admin', createdAt: '2026-12-01T10:00:00Z', updatedAt: '2026-12-01T10:00:00Z',
};

async function settle(fixture: ComponentFixture<unknown>): Promise<void> {
  await fixture.whenStable();
  fixture.detectChanges();
}

function root(fixture: ComponentFixture<unknown>): HTMLElement {
  return fixture.nativeElement as HTMLElement;
}

function button(fixture: ComponentFixture<unknown>, label: string): HTMLButtonElement {
  const found = Array.from(root(fixture).querySelectorAll('button')).find((b) => b.textContent?.trim() === label);
  if (!found) {
    throw new Error(`No button "${label}"`);
  }
  return found;
}

function check(fixture: ComponentFixture<unknown>, selector: string): void {
  root(fixture).querySelector<HTMLInputElement>(selector)!.click();
}

async function openServer(entries: object[]): Promise<ComponentFixture<ServerPageView>> {
  const fixture = TestBed.createComponent(ServerPageView);
  fixture.componentRef.setInput('id', 's1');
  fixture.detectChanges();
  http.expectOne('/ui/api/servers/s1').flush({ info, policy: 'TRUSTED_AUTO', entries, unreviewed: entries.length, manifestRevision: 1, manifest: [], coverage: null, history: [] });
  await settle(fixture);
  return fixture;
}

describe('Server page, user-created mods', () => {
  it('labels each user-created state and counts them', async () => {
    const fixture = await openServer([
      entry('a', ['a'], { registrationId: 1, global: false, status: 'EXCLUDED' }),
      entry('b', ['b'], { registrationId: 2, global: true, status: 'CLASSIFICATION_REQUIRED' }),
      entry('c', ['c'], { registrationId: 3, global: false, status: 'INCOMPATIBLE' }),
      entry('d', []),
    ]);

    const text = root(fixture).textContent;
    expect(text).toContain('User-Created: external review excluded');
    expect(text).toContain('User-Created: classification required');
    expect(text).toContain('User-Created: compatibility conflict');
    expect(text).toContain('3 user-created');
    expect(() => button(fixture, 'Mark as mine')).toThrow();
  });

  it('marks one file as mine with the detected mod id as its name', async () => {
    const fixture = await openServer([entry('drill', ['drill'])]);
    button(fixture, 'Mark as mine').click();
    await settle(fixture);
    expect(root(fixture).querySelector('#mine-form')?.textContent).toContain('drill');

    button(fixture, 'Register').click();

    const request = http.expectOne({ method: 'POST', url: '/ui/api/user-created-mods' });
    expect(request.request.body).toEqual({ serverId: 's1', sha512: 'sha-drill', displayName: 'drill', global: false });
    request.flush(mod);
    http.expectOne('/ui/api/servers/s1').flush({ info, policy: 'TRUSTED_AUTO', entries: [], unreviewed: 0, manifestRevision: 1, manifest: [], coverage: null, history: [] });
    await settle(fixture);
    expect(root(fixture).textContent).toContain('Registered as user-created.');
  });

  it('registers several files only after the confirmation and reports refusals', async () => {
    const fixture = await openServer([entry('one', ['one']), entry('two', ['two'])]);
    check(fixture, 'input[aria-label="Select one.jar"]');
    check(fixture, 'input[aria-label="Select two.jar"]');
    await settle(fixture);
    button(fixture, 'Mark 2 selected as mine').click();
    await settle(fixture);

    button(fixture, 'Register').click();
    http.expectNone('/ui/api/user-created-mods/bulk');
    check(fixture, '#mine-confirm');
    button(fixture, 'Register').click();

    const request = http.expectOne('/ui/api/user-created-mods/bulk');
    expect(request.request.body).toEqual({ serverId: 's1', files: [{ sha512: 'sha-one', displayName: 'one' }, { sha512: 'sha-two', displayName: 'two' }], global: false });
    request.flush({ registered: 1, failures: [{ sha512: 'sha-two', reason: 'A mod id is already registered' }] });
    http.expectOne('/ui/api/servers/s1').flush({ info, policy: 'TRUSTED_AUTO', entries: [], unreviewed: 0, manifestRevision: 1, manifest: [], coverage: null, history: [] });
    await settle(fixture);
    expect(root(fixture).textContent).toContain('Registered 1 of 2 files. two.jar: A mod id is already registered');
  });

  it('removes a registration only after a second click', async () => {
    const fixture = await openServer([entry('a', ['a'], { registrationId: 9, global: false, status: 'EXCLUDED' })]);
    button(fixture, 'Remove User-Created').click();
    await settle(fixture);
    http.expectNone('/ui/api/user-created-mods/9');

    button(fixture, 'Confirm removal').click();

    http.expectOne({ method: 'DELETE', url: '/ui/api/user-created-mods/9' }).flush(mod);
    http.expectOne('/ui/api/servers/s1').flush({ info, policy: 'TRUSTED_AUTO', entries: [entry('a', ['a'])], unreviewed: 1, manifestRevision: 1, manifest: [], coverage: null, history: [] });
    await settle(fixture);
    expect(root(fixture).textContent).toContain('Registration removed.');
    expect(root(fixture).textContent).not.toContain('User-Created:');
  });
});

describe('Server page, review follow-ups', () => {
  it('says that removing a global registration affects every server', async () => {
    const fixture = await openServer([entry('a', ['a'], { registrationId: 9, global: true, status: 'EXCLUDED' })]);
    expect(root(fixture).textContent).toContain('Every server');
    button(fixture, 'Remove User-Created').click();
    await settle(fixture);

    expect(root(fixture).textContent).toContain('This registration applies to every server with this loader.');
    button(fixture, 'Remove for every server').click();
    http.expectOne({ method: 'DELETE', url: '/ui/api/user-created-mods/9' });
  });

  it('does not carry typed details over to another file', async () => {
    const fixture = await openServer([entry('one', ['one']), entry('two', ['two'])]);
    const marks = () => Array.from(root(fixture).querySelectorAll('button')).filter((b) => b.textContent?.trim() === 'Mark as mine');
    marks()[0].click();
    await settle(fixture);
    const name = root(fixture).querySelector<HTMLInputElement>('#mine-name')!;
    name.value = 'Typed for one';
    name.dispatchEvent(new Event('input'));
    const scope = root(fixture).querySelector<HTMLSelectElement>('#mine-scope')!;
    scope.value = 'global';
    scope.dispatchEvent(new Event('change'));

    marks()[1].click();
    await settle(fixture);
    button(fixture, 'Register').click();

    const request = http.expectOne({ method: 'POST', url: '/ui/api/user-created-mods' });
    expect(request.request.body).toEqual({ serverId: 's1', sha512: 'sha-two', displayName: 'two', global: false });
  });

  it('refuses a bulk selection above one hundred files before sending it', async () => {
    const fixture = await openServer(Array.from({ length: 101 }, (_, i) => entry(`m${i}`, [`m${i}`])));
    for (let page = 0; page < 5; page++) {
      root(fixture).querySelectorAll<HTMLInputElement>('#mods-table input[type="checkbox"]').forEach((box) => box.click());
      await settle(fixture);
      if (page < 4) {
        button(fixture, 'Next').click();
        await settle(fixture);
      }
    }

    expect(root(fixture).textContent).toContain('Select at most 100 files at once');
    expect(button(fixture, 'Mark 101 selected as mine').disabled).toBe(true);
  });
});

async function openRegistry(mods: object[] = [mod]): Promise<ComponentFixture<UserCreatedPage>> {
  const fixture = TestBed.createComponent(UserCreatedPage);
  fixture.detectChanges();
  http.expectOne('/ui/api/overview').flush([{ info, policy: 'MANUAL' }]);
  http.expectOne((r) => r.url === '/ui/api/user-created-mods').flush(mods);
  await settle(fixture);
  return fixture;
}

describe('My mods page', () => {
  it('lists registrations with their server and searches with the chosen filters', async () => {
    const fixture = await openRegistry();
    expect(root(fixture).textContent).toContain('Drill cart');
    expect(root(fixture).textContent).toContain('Survival');

    const q = root(fixture).querySelector<HTMLInputElement>('#mods-q')!;
    q.value = 'dri';
    q.dispatchEvent(new Event('input'));
    button(fixture, 'Search').click();

    const request = http.expectOne((r) => r.url === '/ui/api/user-created-mods');
    expect(request.request.params.get('q')).toBe('dri');
    expect(request.request.params.get('sort')).toBe('name');
  });

  it('drops a superseded search and the error of an earlier one', async () => {
    const fixture = await openRegistry();
    button(fixture, 'Search').click();
    http.expectOne((r) => r.url === '/ui/api/user-created-mods').flush(null, { status: 500, statusText: 'Server Error' });
    await settle(fixture);
    expect(root(fixture).querySelector('[role="alert"]')).not.toBeNull();

    button(fixture, 'Search').click();
    const slow = http.expectOne((r) => r.url === '/ui/api/user-created-mods');
    button(fixture, 'Search').click();
    expect(slow.cancelled).toBe(true);
    http.expectOne((r) => r.url === '/ui/api/user-created-mods').flush([mod]);
    await settle(fixture);
    expect(root(fixture).querySelector('[role="alert"]')).toBeNull();
  });

  it('saves an edit and clears the classification with UNKNOWN', async () => {
    const fixture = await openRegistry();
    button(fixture, 'Edit').click();
    await settle(fixture);
    const select = root(fixture).querySelector<HTMLSelectElement>('#edit-class')!;
    select.value = '';
    select.dispatchEvent(new Event('change'));

    button(fixture, 'Save').click();

    const request = http.expectOne({ method: 'PATCH', url: '/ui/api/user-created-mods/7' });
    expect(request.request.body).toEqual({ displayName: 'Drill cart', classification: 'UNKNOWN', sourceRepository: '', notes: '' });
  });

  it('disables a registration and removes it only after confirming', async () => {
    const fixture = await openRegistry();
    button(fixture, 'Disable').click();
    http.expectOne({ method: 'POST', url: '/ui/api/user-created-mods/7/disable' }).flush(mod);
    http.expectOne((r) => r.url === '/ui/api/user-created-mods').flush([{ ...mod, enabled: false }]);
    await settle(fixture);

    button(fixture, 'Remove').click();
    await settle(fixture);
    button(fixture, 'Confirm removal').click();
    http.expectOne({ method: 'DELETE', url: '/ui/api/user-created-mods/7' }).flush(mod);
    http.expectOne((r) => r.url === '/ui/api/user-created-mods').flush([]);
    await settle(fixture);
    expect(root(fixture).textContent).toContain('Registration removed.');
    expect(root(fixture).textContent).toContain('No registrations match.');
  });
});

/** Focuses before clicking, as keyboard activation does. */
async function activate(fixture: ComponentFixture<unknown>, trigger: HTMLElement): Promise<void> {
  trigger.focus();
  trigger.click();
  await settle(fixture);
}

async function escape(fixture: ComponentFixture<unknown>, selector: string): Promise<void> {
  root(fixture).querySelector(selector)!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }));
  await settle(fixture);
}

/** Closes the panel that holds `field`, by keyboard or by its Cancel button. */
async function close(fixture: ComponentFixture<unknown>, how: string, field: string): Promise<void> {
  if (how === 'Escape') {
    await escape(fixture, field);
  } else {
    await activate(fixture, button(fixture, 'Cancel'));
  }
}

const buttons = (fixture: ComponentFixture<unknown>, label: string) => Array.from(root(fixture).querySelectorAll('button')).filter((b) => b.textContent?.trim() === label);

describe('Server page, Mark as mine keyboard', () => {
  const entries = () => [entry('one', ['one']), entry('two', ['two'])];

  it.each(['Escape', 'Cancel'])('focuses Display name on opening; %s returns to that row without writing', async (how) => {
    const fixture = await openServer(entries());
    await activate(fixture, buttons(fixture, 'Mark as mine')[1]);
    expect(document.activeElement?.id).toBe('mine-name');

    await close(fixture, how, '#mine-name');

    expect(root(fixture).querySelector('#mine-form')).toBeNull();
    expect(document.activeElement).toBe(buttons(fixture, 'Mark as mine')[1]);
    expect(http.match(() => true)).toEqual([]);
  });

  it.each(['Escape', 'Cancel'])('focuses the first bulk field; %s returns to the bulk button and keeps the selection', async (how) => {
    const fixture = await openServer(entries());
    check(fixture, 'input[aria-label="Select one.jar"]');
    check(fixture, 'input[aria-label="Select two.jar"]');
    await settle(fixture);
    await activate(fixture, button(fixture, 'Mark 2 selected as mine'));
    expect(document.activeElement?.id).toBe('mine-scope');

    await close(fixture, how, '#mine-scope');

    expect(root(fixture).querySelector('#mine-form')).toBeNull();
    expect(document.activeElement).toBe(button(fixture, 'Mark 2 selected as mine'));
    expect(root(fixture).querySelectorAll('#mods-table input:checked')).toHaveLength(2);
    expect(http.match(() => true)).toEqual([]);
  });

  it('follows the latest row when another file is marked while the panel is open', async () => {
    const fixture = await openServer(entries());
    await activate(fixture, buttons(fixture, 'Mark as mine')[0]);
    await activate(fixture, buttons(fixture, 'Mark as mine')[1]);
    expect(document.activeElement?.id).toBe('mine-name');

    await escape(fixture, '#mine-name');

    expect(document.activeElement).toBe(buttons(fixture, 'Mark as mine')[1]);
  });

  it('closes only the panel Escape is pressed in', async () => {
    const fixture = await openServer(entries());
    await activate(fixture, buttons(fixture, 'Classify')[0]);
    await activate(fixture, buttons(fixture, 'Mark as mine')[1]);

    await escape(fixture, '#mine-name');

    expect(root(fixture).querySelector('#mine-form')).toBeNull();
    expect(root(fixture).querySelector('#classify-form')).not.toBeNull();
  });
});

describe('My mods page, edit panel keyboard', () => {
  const two = [mod, { ...mod, id: 8, displayName: 'Saw' }];

  it.each(['Escape', 'Cancel'])('focuses Display name on opening; %s returns to that row without writing', async (how) => {
    const fixture = await openRegistry(two);
    await activate(fixture, buttons(fixture, 'Edit')[1]);
    expect(document.activeElement?.id).toBe('edit-name');

    await close(fixture, how, '#edit-name');

    expect(root(fixture).querySelector('#edit-name')).toBeNull();
    expect(document.activeElement).toBe(buttons(fixture, 'Edit')[1]);
    expect(http.match(() => true)).toEqual([]);
  });

  it('follows the latest row when another registration is edited while the panel is open', async () => {
    const fixture = await openRegistry(two);
    await activate(fixture, buttons(fixture, 'Edit')[0]);
    await activate(fixture, buttons(fixture, 'Edit')[1]);
    expect(document.activeElement?.id).toBe('edit-name');

    await escape(fixture, '#edit-name');

    expect(document.activeElement).toBe(buttons(fixture, 'Edit')[1]);
  });

  it('focuses the first field after an Edit registration link and returns to the Edit button of that registration', async () => {
    TestBed.inject(Router).resetConfig([{ path: 'user-created', component: UserCreatedPage }]);
    const harness = await RouterTestingHarness.create();
    // Not harness.navigateByUrl: the requests of the new page are still open.
    await TestBed.inject(Router).navigateByUrl('/user-created?edit=8');
    harness.detectChanges();
    http.expectOne('/ui/api/overview').flush([]);
    http.expectOne((r) => r.url === '/ui/api/user-created-mods').flush(two);
    http.expectOne('/ui/api/user-created-mods/8').flush(two[1]);
    await settle(harness.fixture);
    expect(document.activeElement?.id).toBe('edit-name');

    await escape(harness.fixture, '#edit-name');

    expect(root(harness.fixture).querySelector('#edit-name')).toBeNull();
    expect(document.activeElement).toBe(buttons(harness.fixture, 'Edit')[1]);
    expect(http.match(() => true)).toEqual([]);
  });
});

describe('Overview, user-created counters', () => {
  it('shows how many registrations exist and apply', async () => {
    const fixture = TestBed.createComponent(Overview);
    fixture.detectChanges();
    http.expectOne('/ui/api/overview').flush([]);
    http.expectOne('/ui/api/user-created-mods/summary').flush({ total: 4, enabled: 3 });
    await settle(fixture);

    expect(root(fixture).textContent).toContain('4 user-created mods registered');
    expect(root(fixture).textContent).toContain('3 excluded from external review');
  });
});

describe.each(THEMES)('user-created accessibility in $label', (theme) => {
  beforeEach(() => TestBed.inject(ThemeService).select(theme.id));
  // Spec files share one document and localStorage, so a theme left behind breaks the theme specs.
  afterEach(() => {
    localStorage.clear();
    document.documentElement.removeAttribute('data-theme');
    document.documentElement.removeAttribute('data-bs-theme');
  });

  async function violations(fixture: ComponentFixture<unknown>): Promise<string[]> {
    const host = root(fixture);
    document.body.appendChild(host);
    const result = await axe.run(host, { rules: { 'color-contrast': { enabled: false }, region: { enabled: false } } });
    host.remove();
    return result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.html).join(' | ')}`);
  }

  it('has no violations on the registry page with its edit form', async () => {
    const fixture = await openRegistry();
    button(fixture, 'Edit').click();
    await settle(fixture);
    expect(await violations(fixture)).toEqual([]);
  });

  it('has no violations on the bulk form', async () => {
    const fixture = await openServer([entry('one', ['one']), entry('two', ['two'])]);
    check(fixture, 'input[aria-label="Select one.jar"]');
    check(fixture, 'input[aria-label="Select two.jar"]');
    await settle(fixture);
    button(fixture, 'Mark 2 selected as mine').click();
    await settle(fixture);
    expect(await violations(fixture)).toEqual([]);
  });
});
