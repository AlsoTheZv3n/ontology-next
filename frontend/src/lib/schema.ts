import { useQuery } from '@tanstack/react-query'
import { api } from './http'
import type { DataProfile, Json, LinkType, Metric, ObjectType, Properties, PropertyType } from './types'

export const useObjectTypes = () => useQuery({ queryKey: ['schema', 'types'], queryFn: () => api<ObjectType[]>('/api/v1/ontology/object-types'), select: types => [...types].sort((a, b) => a.displayName.localeCompare(b.displayName)) })
export const useLinkTypes = () => useQuery({ queryKey: ['schema', 'links'], queryFn: () => api<LinkType[]>('/api/v1/ontology/link-types') })
export const useDataProfiles = (enabled: boolean) => useQuery({ queryKey: ['data-profiles'], queryFn: () => api<DataProfile[]>('/api/v1/data-profiles'), enabled })
export const useComputed = () => useQuery({ queryKey: ['schema', 'computed'], queryFn: () => api<{ objectType: string; propertyId: string; property: string; formula: string }[]>('/api/v1/computed-properties') })
/** The properties that somebody enters; the others are calculated. */
export function useEntered(properties: PropertyType[]) {
  const computed = new Set(useComputed().data?.map(c => c.propertyId))
  return properties.filter(p => !computed.has(p.id))
}
export interface Model { provider: string; model: string; local: boolean }
export const useLanguageModels = (enabled = true) => useQuery({ queryKey: ['language-models'], queryFn: () => api<{ allowed: string[] | null; inUse: Model | null; configured: Model[]; namesHidden: boolean }>('/api/v1/settings/language-models'), enabled })
export const useMetrics = (objectType?: string) => useQuery({ queryKey: ['schema', 'metrics', objectType], queryFn: () => api<Metric[]>('/api/v1/metrics', { query: { objectType } }), enabled: objectType !== '' })

const OPERATORS = { EQUALS: 'is', NOT_EQUALS: 'is not', CONTAINS: 'contains', GREATER_THAN: '>', GREATER_OR_EQUAL: '≥', LESS_THAN: '<', LESS_OR_EQUAL: '≤', IS_NULL: 'is empty' } as const
export type Operator = keyof typeof OPERATORS
export const operatorName = (o: Operator) => OPERATORS[o]
export const isNumeric = (dataType: string) => ['INTEGER', 'FLOAT', 'DECIMAL'].includes(dataType)

export function operatorsFor(dataType: string): Operator[] {
  if (isNumeric(dataType) || dataType === 'DATE' || dataType === 'DATETIME') return ['EQUALS', 'GREATER_THAN', 'GREATER_OR_EQUAL', 'LESS_THAN', 'LESS_OR_EQUAL', 'IS_NULL']
  if (dataType === 'STRING') return ['CONTAINS', 'EQUALS', 'NOT_EQUALS', 'IS_NULL']
  return dataType === 'ARRAY' ? ['CONTAINS', 'IS_NULL'] : ['EQUALS', 'NOT_EQUALS', 'IS_NULL']
}

/** What a person typed, in the form the platform expects. Throws with a reason if it does not fit. */
export function parse(dataType: string, text: string) {
  if (isNumeric(dataType)) {
    const n = Number(text.replace(/['’\s]/g, ''))
    if (!Number.isFinite(n)) throw new Error(`${text} is not a number`)
    return n
  }
  if (dataType === 'BOOLEAN') return text === 'true'
  if (dataType === 'DATETIME') return text.length === 16 ? new Date(text).toISOString() : text
  if (['JSON', 'ARRAY', 'GEO_POINT', 'QUANTITY'].includes(dataType) || (dataType === 'CODED' && text.startsWith('{'))) {
    try { return JSON.parse(text) } catch { throw new Error('This has to be valid JSON') }
  }
  return text
}

/** A value in the form in which it is typed. */
export const asText = (value: Json | undefined) => value === null || value === undefined ? '' : typeof value === 'object' ? JSON.stringify(value) : String(value)

/** The changes a form makes against the values it began with; null removes a property. */
export function readProperties(form: HTMLFormElement, properties: PropertyType[], before: Properties = {}): Properties {
  const data = new FormData(form), changed: Properties = {}
  for (const p of properties) {
    const text = String(data.get(p.apiName) ?? '')
    if (text === asText(before[p.apiName])) continue
    try {
      changed[p.apiName] = text === '' ? null : parse(p.dataType, text)
    } catch (e) {
      throw new Error(`${p.displayName}: ${(e as Error).message}`, { cause: e })
    }
  }
  return changed
}
