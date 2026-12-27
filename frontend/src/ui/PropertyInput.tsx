import { asText, isNumeric } from '@/lib/schema'
import type { Json, PropertyType } from '@/lib/types'
import { Input, Select, Textarea } from '@/ui'

/** The input that fits the type of a property. */
export function PropertyInput({ property: p, name, value, className, required }: { property: Pick<PropertyType, 'dataType' | 'enumValues' | 'displayName'>; name: string; value?: Json; className?: string; required?: boolean }) {
  const text = asText(value), common = { name, className, required, defaultValue: text }
  if (p.dataType === 'ENUM' || p.dataType === 'BOOLEAN') {
    return <Select {...common}><option value="" />{(p.dataType === 'BOOLEAN' ? ['true', 'false'] : p.enumValues ?? []).map(v => <option key={v}>{v}</option>)}</Select>
  }
  if (p.dataType === 'DATE') return <Input type="date" {...common} />
  if (p.dataType === 'DATETIME') return <Input type="text" placeholder="2026-12-31T08:30:00Z" {...common} />
  if (['JSON', 'ARRAY', 'GEO_POINT', 'QUANTITY'].includes(p.dataType) && !className) return <Textarea {...common} className="font-mono" placeholder={p.dataType === 'QUANTITY' ? '{"value": 5, "unit": "mg"}' : p.dataType === 'GEO_POINT' ? '{"lat": 47.4, "lon": 8.1}' : ''} />
  return <Input inputMode={isNumeric(p.dataType) ? 'decimal' : undefined} placeholder={p.dataType === 'CODED' && !className ? '{"system": "…", "code": "…"}' : undefined} {...common} />
}
