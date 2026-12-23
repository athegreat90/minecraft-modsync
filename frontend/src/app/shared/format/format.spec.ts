import { describe, expect, it } from 'vitest';
import { formatAge, formatTimestamp, humanize } from './format';

describe('formatTimestamp', () => {
  it('drops the microseconds and keeps the seconds', () => {
    const text = formatTimestamp('2026-11-15T16:43:40.123456Z');
    expect(text).not.toContain('123456');
    expect(text).not.toContain('T16');
    expect(text).toMatch(/40/);
  });

  it('shows a dash for an absent value', () => {
    expect(formatTimestamp(null)).toBe('—');
    expect(formatTimestamp(undefined)).toBe('—');
    expect(formatTimestamp('')).toBe('—');
  });

  it('returns text that is not a date unchanged', () => {
    expect(formatTimestamp('t')).toBe('t');
  });
});

describe('humanize', () => {
  it('writes machine names in sentence case', () => {
    expect(humanize('SERVER_ONLY')).toBe('Server only');
    expect(humanize('UP_TO_DATE')).toBe('Up to date');
    expect(humanize('unreviewed')).toBe('Unreviewed');
    expect(humanize('TRUSTED_AUTO')).toBe('Trusted auto');
  });

  it('shows a dash for an absent value', () => {
    expect(humanize(null)).toBe('—');
  });

  it.each([
    ['MANUAL', 'Manual'],
    ['REVIEW_UNKNOWN', 'Review unknown'],
    ['CLIENT', 'Client'],
    ['ADMIN', 'Admin'],
  ])('labels the policy or role %s', (value, label) => {
    expect(humanize(value)).toBe(label);
  });
});

describe('formatAge', () => {
  const seen = '2026-11-15T16:00:00Z';
  const at = (minutes: number) => Date.parse(seen) + minutes * 60_000;

  it('says how long ago an instant was, in the largest whole unit', () => {
    expect(formatAge(seen, at(0))).toBe('just now');
    expect(formatAge(seen, at(0.9))).toBe('just now');
    expect(formatAge(seen, at(12))).toBe('12 min ago');
    expect(formatAge(seen, at(185))).toBe('3 h ago');
    expect(formatAge(seen, at(60 * 24 * 2 + 5))).toBe('2 d ago');
  });

  it('treats an instant slightly in the future (clock skew) as just now', () => {
    expect(formatAge(seen, at(-3))).toBe('just now');
  });

  it('shows nothing for an absent value or text that is not a date', () => {
    expect(formatAge(null, at(5))).toBe('');
    expect(formatAge(undefined, at(5))).toBe('');
    expect(formatAge('t', at(5))).toBe('');
  });
});
