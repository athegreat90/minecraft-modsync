import { ParamMap, Params } from '@angular/router';
import { EntryRow } from '../../core/api/models';

/** A value of the address bar and its label. Each list is in the order of its values, which is also the sort order. */
type Option = readonly [value: string, label: string];

export const PROVIDER_OPTIONS: readonly Option[] = [
  ['curseforge', 'CurseForge'],
  ['modrinth', 'Modrinth'],
  ['unknown', 'Unknown provider'],
  ['user-created', 'User-Created'],
];

export const STATUS_OPTIONS: readonly Option[] = [
  ['both-required', 'Both required'],
  ['client-only', 'Client only'],
  ['client-optional', 'Client optional'],
  ['client-required', 'Client required'],
  ['provider-unavailable', 'Provider unavailable'],
  ['server-only', 'Server only'],
  ['unknown', 'Unknown'],
  ['unreviewed', 'Unreviewed'],
  ['waiting', 'Waiting for automatic classification'],
];

export const SORT_OPTIONS: readonly Option[] = [
  ['name', 'Name'],
  ['status', 'Status'],
  ['provider', 'Provider'],
];

/** What the mods table shows. An empty string means "any", or the inventory order for `sort`. */
export interface InventoryView {
  readonly q: string;
  readonly review: boolean;
  readonly provider: string;
  readonly status: string;
  readonly sort: string;
  readonly dir: 'asc' | 'desc';
  /** Zero-based; may point past the end of the list. */
  readonly page: number;
}

export const DEFAULT_VIEW: InventoryView = { q: '', review: false, provider: '', status: '', sort: '', dir: 'asc', page: 0 };

/** Reads the view from the address; a value it does not know counts as absent. */
export function parseView(params: ParamMap): InventoryView {
  const known = (name: string, options: readonly Option[]) => options.find(([value]) => value === params.get(name))?.[0] ?? '';
  const sort = known('sort', SORT_OPTIONS);
  const page = params.get('page') ?? '';
  return {
    q: params.get('q') ?? '',
    review: params.get('review') === '1',
    provider: known('provider', PROVIDER_OPTIONS),
    status: known('status', STATUS_OPTIONS),
    sort,
    dir: sort && params.get('dir') === 'desc' ? 'desc' : 'asc',
    page: /^[1-9]\d*$/.test(page) ? Number(page) - 1 : 0,
  };
}

/** `params` with the view written into it; parameters the view does not own are kept, default values are left out. */
export function withView(params: Params, view: InventoryView): Params {
  const next: Params = { ...params };
  const own: Record<keyof InventoryView, string> = {
    q: view.q,
    review: view.review ? '1' : '',
    provider: view.provider,
    status: view.status,
    sort: view.sort,
    dir: view.sort && view.dir === 'desc' ? 'desc' : '',
    page: view.page > 0 ? String(view.page + 1) : '',
  };
  for (const [name, value] of Object.entries(own)) {
    if (value) {
      next[name] = value;
    } else {
      delete next[name];
    }
  }
  return next;
}

function providerOf(entry: EntryRow): string {
  return entry.provider?.toLowerCase() ?? (entry.userCreated ? 'user-created' : 'unknown');
}

function statusOf(entry: EntryRow): string {
  if (entry.classification) {
    return entry.classification.toLowerCase().replace('_', '-');
  }
  switch (entry.reviewState) {
    case 'PENDING_PROVIDER':
      return 'provider-unavailable';
    case 'AWAITING_EVALUATION':
      return 'waiting';
    default:
      return 'unreviewed';
  }
}

const collator = new Intl.Collator('en', { numeric: true, sensitivity: 'base' });

/** The entries the view asks for, all pages of them. Equal sort keys go by name; `desc` is the exact reverse of `asc`. */
export function applyView(entries: readonly EntryRow[], view: InventoryView): readonly EntryRow[] {
  const needle = view.q.trim().toLowerCase();
  const found = entries.filter(
    (e) =>
      (!view.review || statusOf(e) === 'unreviewed') &&
      (!view.provider || providerOf(e) === view.provider) &&
      (!view.status || statusOf(e) === view.status) &&
      e.fileName.toLowerCase().includes(needle),
  );
  if (!view.sort) {
    return found;
  }
  const key = view.sort === 'status' ? statusOf : view.sort === 'provider' ? providerOf : () => '';
  found.sort((a, b) => collator.compare(key(a), key(b)) || collator.compare(a.fileName, b.fileName));
  return view.dir === 'desc' ? found.reverse() : found;
}
