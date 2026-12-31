import { useQuery } from '@tanstack/react-query'
import { useState } from 'react'
import { label } from '@/lib/format'
import { gql } from '@/lib/http'
import type { ObjectItem, ObjectType } from '@/lib/types'
import { Button, Field, Input } from '@/ui'

/** Finds an object by its name. */
export function ObjectPicker({ type, disabled, onPick }: { type?: ObjectType; disabled?: boolean; onPick: (o: ObjectItem) => void }) {
  const [text, setText] = useState('')
  const property = type?.properties.find(p => ['name', 'title', 'familyName'].includes(p.apiName)) ?? type?.properties.find(p => p.dataType === 'STRING')
  const found = useQuery({
    queryKey: ['objects', type?.apiName, 'pick', text], enabled: !!type && !!property && text.length > 1,
    queryFn: () => gql<{ searchObjects: { items: ObjectItem[] } }>('query($t: String!, $f: [FilterInput!]) { searchObjects(objectType: $t, filter: $f, pagination: {limit: 8}) { items { id objectType properties version createdAt updatedAt } } }',
      { t: type!.apiName, f: [{ property: property!.apiName, operator: property!.sensitivity === 'IDENTIFYING' ? 'EQUALS' : 'CONTAINS', value: text }] }).then(d => d.searchObjects.items),
  })
  return (
    <div>
      <Field label={`${type?.displayName ?? 'Object'} with ${property?.displayName ?? 'text'}`}><Input value={text} onChange={e => setText(e.target.value)} className="w-64" /></Field>
      {text.length > 1 && <div className="mt-3 flex flex-wrap gap-2">{found.data?.length === 0 && <span className="text-sm text-on-surface-dim">Nothing found</span>}
        {found.data?.map(o => <Button key={o.id} type="button" disabled={disabled} onClick={() => { setText(''); onPick(o) }}>{label(o)}</Button>)}</div>}
    </div>
  )
}
