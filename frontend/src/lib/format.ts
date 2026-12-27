import type { Json, ObjectItem, Observation, Properties, Trigger } from './types'

const number = new Intl.NumberFormat('en-CH', { maximumFractionDigits: 6 })
const compact = new Intl.NumberFormat('en-CH', { notation: 'compact', maximumFractionDigits: 2 })

export const showNumber = (n: number) => number.format(n)
export const showCompact = (n: number) => Math.abs(n) >= 100_000 ? compact.format(n) : number.format(n)
/** Values refer to days in UTC. */
export const showDay = (iso: string | null | undefined) => iso ? iso.slice(0, 10) : '–'
export const showTime = (iso: string | null | undefined) => iso ? new Date(iso).toLocaleString('en-CH', { dateStyle: 'medium', timeStyle: 'short' }) : '–'

export function showValue(value: Json | undefined): string {
  if (value === null || value === undefined) return '–'
  if (typeof value === 'number') return showNumber(value)
  if (typeof value === 'boolean') return value ? 'yes' : 'no'
  if (typeof value === 'string') return value
  if (!Array.isArray(value)) {
    if (typeof value.code === 'string' && typeof value.system === 'string') return typeof value.display === 'string' ? `${value.display} (${value.code})` : value.code
    if (typeof value.value === 'number' && typeof value.unit === 'string') return `${typeof value.comparator === 'string' ? value.comparator + ' ' : ''}${showNumber(value.value)} ${value.unit}`
  }
  return JSON.stringify(value)
}

export const showAmount = (o: Pick<Observation, 'value' | 'currency' | 'unit'>) => [showCompact(o.value), o.currency, o.unit].filter(Boolean).join(' ')

export function label(o: Pick<ObjectItem, 'objectType'> & { properties: Properties }): string {
  for (const name of ['name', 'displayName', 'title', 'label', 'familyName', 'no', 'key', 'accessionNumber', 'seriesId']) {
    const value = o.properties[name]
    if (typeof value === 'string' && value.trim()) return value
  }
  const first = Object.values(o.properties).find(v => typeof v === 'string' && v.trim())
  return first ? showValue(first) : o.objectType
}

/** The page of this application that a notification is about. */
export function pageOf(link: string | null): string | null {
  if (!link) return null
  if (link.startsWith('/actions/')) return '/actions'
  return /^\/(objects|connectors|workflows|actions|duplicates)(\/|$)/.test(link) ? link : null
}

export const triggerText = (t: Trigger) => t.type === 'SCHEDULE' ? `at ${t.cron}` : t.type === 'MANUAL' ? 'by hand' : `${t.objectType ?? t.linkType} ${t.type.split('_')[1].toLowerCase()}`
