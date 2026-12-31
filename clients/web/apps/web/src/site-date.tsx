import { useLanguage } from './i18n.js';

// Calendar-only values have no time zone. Keep their day even west of UTC.
// Validate the written date first because Date normalizes e.g. Feb 30 to March.
function parseSiteDate(value: string) {
  if (!/^\d{4}-\d\d-\d\d(?:[T ]\d\d:\d\d(?::\d\d(?:\.\d+)?)?(?:Z|[+-]\d\d:?\d\d)?)?$/.test(value)) return;
  const day = value.slice(0, 10);
  const midnight = new Date(day + 'T00:00:00Z');
  if (!Number.isFinite(midnight.getTime()) || midnight.toISOString().slice(0, 10) !== day) return;
  const calendarOnly = value.length === 10;
  const date = calendarOnly ? midnight : new Date(value.replace(' ', 'T'));
  if (Number.isFinite(date.getTime())) return { date, calendarOnly };
}

export function siteCalendarDay(value: string) {
  const parsed = parseSiteDate(value);
  if (!parsed) return;
  if (parsed.calendarOnly) return value;
  const { date } = parsed;
  return [String(date.getFullYear()).padStart(4, '0'), String(date.getMonth() + 1).padStart(2, '0'),
    String(date.getDate()).padStart(2, '0')].join('-');
}

export function SiteDate({ value }: { value: string }) {
  const language = useLanguage();
  const parsed = parseSiteDate(value);
  if (!parsed) return <>{value}</>;
  const { date, calendarOnly } = parsed;
  const label = calendarOnly
    ? date.toLocaleDateString(language, { dateStyle: 'medium', timeZone: 'UTC' })
    : date.toLocaleString(language, { dateStyle: 'medium', timeStyle: 'short' });
  return <time dateTime={calendarOnly ? value : date.toISOString()} title={value}>{label}</time>;
}
