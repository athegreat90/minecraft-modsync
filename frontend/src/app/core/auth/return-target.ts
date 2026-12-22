import { DefaultUrlSerializer, PRIMARY_OUTLET, type UrlTree } from '@angular/router';

/**
 * The one application page a browser should open after sign-in, kept for the tab only.
 *
 * A target is a hint, never authorization: it is checked where it is used (the sign-in page, the start page guard) and the
 * server still decides what the page may show. Besides the target and the store time, only the owning account's username (or `null`
 * for an anonymous visit) is kept; no passwords, tokens or other secrets are stored here.
 */

/** Page routes a target may name, mirroring the routes the server forwards to the shell. `:id` matches one record id. */
const PAGE_ROUTES: readonly (readonly string[])[] = [
  ['account'],
  ['user-created'],
  ['users'],
  ['users', 'new'],
  ['users', ':id'],
  ['servers', ':id'],
  ['servers', ':id', 'updates'],
];
/** Query keys a target may keep. Any other key makes the target ambiguous, so the whole target is refused. */
const QUERY_KEYS: ReadonlySet<string> = new Set(['edit', 'enabled', 'page', 'q', 'role', 'sort', 'status']);
/** One record id: plain letters, digits and `._~-`, but never a single or double dot segment. Mirrors `DashboardReturnTarget.kt`. */
const RECORD_ID = /^(?!\.{1,2}$)[A-Za-z0-9._~-]{1,128}$/;
/** One plain query value: letters, digits, spaces and `._,:@-`, with no control characters, slashes, percent signs or hashes. */
const QUERY_VALUE = /^[\p{L}\p{N} ._,:@-]{1,200}$/u;
const FRAGMENT = /^[\w.~:-]{1,128}$/;
/** Anything outside printable ASCII, backslashes, matrix and outlet delimiters, and encoded delimiters or percent signs. */
const UNSAFE = /[^\x21-\x7e]|[\\();]|%(?:2f|3f|23|25|3b|28|29|5c)/i;
/** A doubled slash, or a trailing slash before the query, the fragment or the end: both are ambiguous, not page routes. */
const AMBIGUOUS_SLASH = /\/\/|\/(?:[?#]|$)/;
const MAX_LENGTH = 2048;
const STORAGE_KEY = 'modsync.returnTarget';
/** How long a pending target waits for sign-in. */
const TTL_MS = 15 * 60 * 1000;

const serializer = new DefaultUrlSerializer();

/** What the tab stores: the target, the account it is bound to (`null` for anonymous visits) and when it was stored. */
interface StoredTarget {
  readonly url: string;
  readonly owner: string | null;
  readonly at: number;
}

/**
 * Checks a target and returns its canonical form, or `null` when it may not be used.
 *
 * Only absolute application paths of printable ASCII are parsed, by Angular's own URL serializer. The path must name one of the
 * page routes with no matrix parameters or outlets, every query key must be an allowed key with one plain value, and the fragment
 * must be a plain token. Malformed encodings, external or protocol-relative addresses, other schemes, dot segments, the sign-in and
 * API paths, the root and anything unknown are refused.
 *
 * @param raw Value from a query parameter, storage or a navigation; any type is accepted and checked.
 * @returns The canonical URL (path, query and fragment), or `null`.
 */
export function validateReturnTarget(raw: unknown): string | null {
  if (
    typeof raw !== 'string' ||
    raw.length > MAX_LENGTH ||
    !raw.startsWith('/') ||
    UNSAFE.test(raw) ||
    AMBIGUOUS_SLASH.test(raw)
  ) {
    return null;
  }
  let tree: UrlTree;
  try {
    tree = serializer.parse(raw);
  } catch {
    return null;
  }
  if (!isAllowedQuery(tree.queryParams) || (tree.fragment !== null && !FRAGMENT.test(tree.fragment)) || !isPageRoute(tree)) {
    return null;
  }
  return serializer.serialize(tree);
}

/** True when every query key is allowed and carries exactly one plain value. */
function isAllowedQuery(params: UrlTree['queryParams']): boolean {
  return Object.entries(params).every(
    ([key, value]) => QUERY_KEYS.has(key) && typeof value === 'string' && QUERY_VALUE.test(value),
  );
}

/** True when the parsed path has only the primary outlet, no matrix parameters, and matches one of the page routes. */
function isPageRoute(tree: UrlTree): boolean {
  const primary = tree.root.children[PRIMARY_OUTLET];
  if (!primary || Object.keys(tree.root.children).length !== 1 || Object.keys(primary.children).length > 0) {
    return false;
  }
  if (primary.segments.some((segment) => Object.keys(segment.parameters).length > 0)) {
    return false;
  }
  const path = primary.segments.map((segment) => segment.path);
  return PAGE_ROUTES.some(
    (route) =>
      route.length === path.length &&
      route.every((part, index) => (part === ':id' ? RECORD_ID.test(path[index] ?? '') : part === path[index])),
  );
}

/**
 * Keeps `raw` as the pending target for the next sign-in, bound to the account it was asked from (`null` for an anonymous visit).
 * An invalid `raw` clears any earlier pending target, so an older target cannot open after this sign-in.
 *
 * @returns The canonical target, or `null` when it is refused and nothing is stored.
 */
export function rememberReturnTarget(raw: unknown, owner: string | null): string | null {
  const url = validateReturnTarget(raw);
  if (url === null) {
    forgetReturnTargets();
    return null;
  }
  save({ url, owner, at: Date.now() });
  return url;
}

/**
 * Keeps the target the sign-in address carries. When the same canonical target is already stored for this tab, a reload of the
 * sign-in page keeps that record as it is, so its owner binding and store time are not renewed. Other targets are stored as
 * anonymous visits, as in {@link rememberReturnTarget}.
 *
 * @returns The canonical target, or `null` when it is refused and nothing is stored.
 */
export function rememberLoginReturnTarget(raw: unknown): string | null {
  const url = validateReturnTarget(raw);
  if (url === null) {
    forgetReturnTargets();
    return null;
  }
  // Read before readStored, which would delete a stale record; an expired record keeps its old time and is still refused at use.
  if (parseFields(load())?.url === url) {
    return url;
  }
  save({ url, owner: null, at: Date.now() });
  return url;
}

/**
 * Hands the pending target to the start page after a sign-in. The record is removed whether or not this account may use it, so a
 * target is used at most once and a later visit (or the browser's history) cannot replay it.
 *
 * @param username Account that has just signed in, or `null` when unknown.
 * @returns The canonical target, or `null` when there is none, it expired, or it belongs to another account.
 */
export function consumeReturnTarget(username: string | null): string | null {
  const stored = readStored();
  forgetReturnTargets();
  if (stored === null) {
    return null;
  }
  return stored.owner === null || stored.owner === username ? stored.url : null;
}

/** Removes every pending target of this tab: used on explicit sign-out, on a denial and when a page opens without one. */
export function forgetReturnTargets(): void {
  save(null);
}

/**
 * Reads and checks the stored record. Malformed, unknown-shaped, future-dated, stale or invalid records are removed and read as
 * no record.
 */
function readStored(): StoredTarget | null {
  const fields = parseFields(load());
  const url = validateReturnTarget(fields?.url);
  const rawOwner = fields?.owner;
  const owner = typeof rawOwner === 'string' || rawOwner === null ? rawOwner : undefined;
  const rawAt = fields?.at;
  const at = typeof rawAt === 'number' && Number.isFinite(rawAt) ? rawAt : undefined;
  const now = Date.now();
  if (url === null || owner === undefined || at === undefined || at > now || now - at > TTL_MS) {
    forgetReturnTargets();
    return null;
  }
  return { url, owner, at };
}

/** Parses the stored JSON into an object; anything else is treated as no record. */
function parseFields(raw: string | null): Partial<Record<keyof StoredTarget, unknown>> | undefined {
  if (raw === null) {
    return undefined;
  }
  try {
    const value: unknown = JSON.parse(raw);
    return typeof value === 'object' && value !== null ? (value as Partial<Record<keyof StoredTarget, unknown>>) : undefined;
  } catch {
    return undefined;
  }
}

function load(): string | null {
  try {
    return sessionStorage.getItem(STORAGE_KEY);
  } catch {
    return null;
  }
}

function save(value: StoredTarget | null): void {
  try {
    if (value === null) {
      sessionStorage.removeItem(STORAGE_KEY);
    } else {
      sessionStorage.setItem(STORAGE_KEY, JSON.stringify(value));
    }
  } catch {
    // Storage is unavailable (for example in a restricted browser mode): the target is simply not kept.
  }
}
