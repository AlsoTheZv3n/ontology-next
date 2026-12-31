import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Plus, X } from 'lucide-react'
import { useRef, useState, type FormEvent } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { label, showNumber, showValue } from '@/lib/format'
import { api, gql } from '@/lib/http'
import { asText, operatorName, operatorsFor, parse, readProperties, useEntered, useLanguageModels, useObjectTypes, type Operator } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { Json, ObjectItem, ObjectType, PropertyType } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Input, Loaded, Loading, Page, Select, Table, Textarea } from '@/ui'
import { PropertyInput } from '@/ui/PropertyInput'

interface Condition { property: string; operator: Operator; value: Json }
interface Result { items: ObjectItem[]; totalCount: number; hasNextPage: boolean; cursor: string | null }
const PAGE = 50

const SEARCH = `query($t: String!, $f: [FilterInput!], $s: SortInput, $p: PaginationInput) {
  searchObjects(objectType: $t, filter: $f, sort: $s, pagination: $p) { items { id objectType properties version createdAt updatedAt } totalCount hasNextPage cursor } }`

export default function Objects() {
  const { type } = useParams()
  const types = useObjectTypes()
  if (!types.data) return <Page title="Objects"><Loaded query={types}>{() => null}</Loaded></Page>
  const current = types.data.find(t => t.apiName === type) ?? types.data[0]
  if (!current) return <Page title="Objects"><Card><Empty>There are no object types yet.</Empty></Card></Page>
  return <TypeView key={current.apiName} type={current} types={types.data} />
}

function TypeView({ type, types }: { type: ObjectType; types: ObjectType[] }) {
  const navigate = useNavigate()
  const { can } = useSession()
  const [conditions, setConditions] = useState<Condition[]>([])
  const [sort, setSort] = useState<{ property: string; descending: boolean } | null>(null)
  const [cursors, setCursors] = useState<string[]>([])
  const [meaning, setMeaning] = useState('')
  const [creating, setCreating] = useState(false)
  const cursor = cursors[cursors.length - 1] ?? null
  const page = useQuery<Result>({
    queryKey: ['objects', type.apiName, conditions, sort, cursor], placeholderData: keepPreviousData, enabled: !meaning,
    queryFn: ({ signal }) => gql<{ searchObjects: Result }>(SEARCH, { t: type.apiName, f: conditions, s: sort, p: { limit: PAGE, cursor } }, signal).then(d => d.searchObjects),
  })
  const similar = useQuery({
    queryKey: ['objects', type.apiName, 'meaning', meaning], enabled: !!meaning,
    queryFn: () => gql<{ semanticSearch: { similarity: number; object: ObjectItem }[] }>(
      'query($q: String!, $t: String!) { semanticSearch(query: $q, objectType: $t, limit: 30) { similarity object { id objectType properties version createdAt updatedAt } } }', { q: meaning, t: type.apiName }).then(d => d.semanticSearch),
  })
  const change = (next: Condition[]) => { setConditions(next); setCursors([]) }
  return (
    <Page title={type.displayName} description={type.description} actions={<>
      <Select aria-label="Object type" className="w-52" value={type.apiName} onChange={e => navigate(`/browse/${e.target.value}`)}>{types.map(t => <option key={t.id} value={t.apiName}>{t.displayName}</option>)}</Select>
      {can('objects:write') && <Button kind="primary" onClick={() => setCreating(true)}><Plus size={16} />New</Button>}
    </>}>
      <Card>
        <div className="flex flex-wrap items-end gap-6">
          <FilterForm properties={type.properties} onAdd={c => change([...conditions, c])} />
          <form className="flex items-end gap-2" onSubmit={e => { e.preventDefault(); setMeaning(String(new FormData(e.currentTarget).get('meaning')).trim()) }}>
            <Field label="Search by meaning"><Input name="meaning" placeholder="Describe what you look for" className="w-64" /></Field>
            <Button type="submit">Search</Button>
          </form>
        </div>
        {(conditions.length > 0 || meaning) && <div className="mt-4 flex flex-wrap gap-2">
          {meaning ? <Chip onRemove={() => setMeaning('')}>like “{meaning}”</Chip>
            : conditions.map((c, i) => <Chip key={i} onRemove={() => change(conditions.filter((_, j) => j !== i))}>{c.property} {operatorName(c.operator)} {c.operator !== 'IS_NULL' && showValue(c.value)}</Chip>)}
        </div>}
      </Card>
      <Card padded={false} title={meaning ? 'Closest first' : page.data ? `${showNumber(page.data.totalCount)} objects` : 'Objects'} actions={!meaning && <>
        <Button disabled={cursors.length === 0} onClick={() => setCursors(cursors.slice(0, -1))}>Previous</Button>
        <Button disabled={!page.data?.hasNextPage} onClick={() => setCursors([...cursors, page.data!.cursor!])}>Next</Button></>}>
        {meaning ? <Loaded query={similar}>{hits => hits.length === 0 ? <Empty>Nothing similar was found. New objects can be searched after a few seconds.</Empty>
          : <Rows items={hits.map(h => h.object)} type={type} badge={i => `${Math.round(hits[i].similarity * 100)} %`} />}</Loaded>
          : page.error ? <div className="p-5"><ErrorBox error={page.error} /></div> : !page.data ? <Loading />
            : page.data.items.length === 0 ? <Empty>No object matches.</Empty> : <Rows items={page.data.items} type={type} sort={sort} onSort={p => { setSort(sort?.property === p ? { property: p, descending: !sort.descending } : { property: p, descending: false }); setCursors([]) }} />}
      </Card>
      {creating && <Create type={type} onClose={() => setCreating(false)} />}
    </Page>
  )
}

function Chip({ children, onRemove }: { children: React.ReactNode; onRemove: () => void }) {
  return <span className="inline-flex items-center gap-1.5 rounded-lg bg-surface-highest py-1 pl-3 pr-1.5 text-xs">{children}<button type="button" aria-label="Remove" onClick={onRemove} className="cursor-pointer rounded p-0.5 hover:bg-surface-bright"><X size={13} /></button></span>
}

const COLUMNS = 6
const UNSORTABLE = ['JSON', 'ARRAY', 'CODED', 'QUANTITY', 'GEO_POINT', 'BOOLEAN']

/** The first properties that have a value here; what every object is called by already is left out. */
function columnsOf(type: ObjectType, items: ObjectItem[]) {
  const named = type.properties.find(p => items.every(o => showValue(o.properties[p.apiName]) === label(o)))
  const filled = type.properties.filter(p => p !== named && items.some(o => o.properties[p.apiName] !== undefined && o.properties[p.apiName] !== null))
  return { named, columns: filled.slice(0, COLUMNS) }
}

function Rows({ items, type, badge, sort, onSort }: { items: ObjectItem[]; type: ObjectType; badge?: (i: number) => string; sort?: { property: string; descending: boolean } | null; onSort?: (property: string) => void }) {
  const { named, columns } = columnsOf(type, items)
  const head = (c: PropertyType) => onSort && !UNSORTABLE.includes(c.dataType)
    ? <button key={c.id} type="button" className="cursor-pointer hover:text-on-surface" onClick={() => onSort(c.apiName)}>{c.displayName}{sort?.property === c.apiName && (sort.descending ? ' ↓' : ' ↑')}</button> : c.displayName
  return <Table head={[named ? head(named) : type.displayName, ...columns.map(head)]}>{items.map((o, i) => (
    <tr key={o.id}>
      <td className="whitespace-nowrap"><Link className="font-medium text-blue-300 hover:underline" to={`/objects/${o.id}`}>{label(o)}</Link>{badge && <span className="ml-2"><Badge>{badge(i)}</Badge></span>}</td>
      {columns.map(c => <td key={c.id} className="max-w-64 truncate" title={showValue(o.properties[c.apiName])}>{showValue(o.properties[c.apiName])}</td>)}
    </tr>))}</Table>
}

export function FilterForm({ properties, onAdd }: { properties: PropertyType[]; onAdd: (c: Condition) => void }) {
  const usable = properties.filter(p => !['JSON', 'GEO_POINT', 'QUANTITY'].includes(p.dataType))
  const [name, setName] = useState(usable[0]?.apiName ?? '')
  const property = usable.find(p => p.apiName === name)
  const operators = operatorsFor(property?.dataType ?? 'STRING')
  const [operator, setOperator] = useState<Operator>(operators[0])
  const [error, setError] = useState('')
  const chosen = operators.includes(operator) ? operator : operators[0]
  const add = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault()
    const text = String(new FormData(e.currentTarget).get('value') ?? '')
    if (!property || (chosen !== 'IS_NULL' && !text)) return
    try {
      onAdd({ property: name, operator: chosen, value: chosen === 'IS_NULL' ? true : parse(property.dataType, text) })
      setError('')
      e.currentTarget.reset()
    } catch (problem) { setError((problem as Error).message) }
  }
  if (!property) return null
  return (
    <form className="flex flex-wrap items-end gap-2" onSubmit={add}>
      <Field label="Property"><Select value={name} onChange={e => setName(e.target.value)} className="w-44">{usable.map(p => <option key={p.id} value={p.apiName}>{p.displayName}</option>)}</Select></Field>
      <Field label="Condition"><Select value={chosen} onChange={e => setOperator(e.target.value as Operator)} className="w-28">{operators.map(o => <option key={o} value={o}>{operatorName(o)}</option>)}</Select></Field>
      {chosen !== 'IS_NULL' && <Field label="Value" error={error}><PropertyInput property={property} name="value" className="w-44" /></Field>}
      <Button type="submit">Add filter</Button>
    </form>
  )
}

function Create({ type, onClose }: { type: ObjectType; onClose: () => void }) {
  const entered = useEntered(type.properties)
  const form = useRef<HTMLFormElement>(null)
  const navigate = useNavigate()
  const queries = useQueryClient()
  const create = useMutation({
    mutationFn: (form: HTMLFormElement) => Promise.resolve().then(() => api<ObjectItem>('/api/v1/objects', { body: { objectType: type.apiName, properties: readProperties(form, entered) } })),
    onSuccess: o => { queries.invalidateQueries({ queryKey: ['objects', type.apiName] }); navigate(`/objects/${o.id}`) },
  })
  const [found, setFound] = useState<Extraction | null>(null)
  const fill = (extraction: Extraction) => {
    setFound(extraction)
    for (const v of extraction.values) {
      const input = form.current?.elements.namedItem(v.property)
      if (input instanceof HTMLInputElement || input instanceof HTMLSelectElement || input instanceof HTMLTextAreaElement) input.value = asText(v.value)
    }
  }
  const hint = (p: PropertyType) => {
    const v = found?.values.find(f => f.property === p.apiName)
    return v ? `“${v.quote}” – ${Math.round(v.confidence * 100)} % sure${v.confidence <= 0.5 ? ', please check' : ''}` : p.description
  }
  return (
    <Dialog title={`New: ${type.displayName}`} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" type="submit" form="create" disabled={create.isPending}>Create</Button></>}>
      <FromText type={type} onFound={fill} />
      <form id="create" ref={form} className="space-y-4" onSubmit={e => { e.preventDefault(); create.mutate(e.currentTarget) }}>
        {entered.map(p => <Field key={p.id} label={p.displayName + (p.isRequired ? ' *' : '')} hint={hint(p)}><PropertyInput property={p} name={p.apiName} required={p.isRequired} /></Field>)}
      </form>
      <ErrorBox error={create.error} />
    </Dialog>
  )
}

interface Extraction { values: { property: string; value: Json; confidence: number; quote: string }[] }
const EXTRACT = 'query($text: String!, $type: String!) { extractProperties(rawText: $text, targetObjectType: $type) { values { property value confidence quote } } }'

/** Lets the language model propose values. The person sees them in the form and creates the object. */
function FromText({ type, onFound }: { type: ObjectType; onFound: (found: Extraction) => void }) {
  const { can } = useSession()
  const [text, setText] = useState('')
  const setting = useLanguageModels(can('agent:use'))
  const extract = useMutation({ mutationFn: () => gql<{ extractProperties: Extraction }>(EXTRACT, { text, type: type.apiName }).then(d => d.extractProperties), onSuccess: onFound })
  const model = setting.data?.inUse
  if (!model) return null
  return (
    <details className="mb-5 rounded-lg border border-outline-variant/40 p-3">
      <summary className="cursor-pointer text-sm">Fill in from a text</summary>
      <form className="mt-3 space-y-3" onSubmit={e => { e.preventDefault(); extract.mutate() }}>
        <Field label="Text" hint={model.local ? 'It is read by a model on your own infrastructure.' : `It is sent to ${model.provider}${setting.data?.namesHidden ? ', without the names of people that are known here' : ''}.`}>
          <Textarea rows={5} maxLength={20000} value={text} onChange={e => setText(e.target.value)} /></Field>
        <div className="flex items-center gap-3"><Button type="submit" disabled={!text.trim() || extract.isPending}>Suggest values</Button>
          {extract.data && <p role="status" className="text-sm text-on-surface-dim">{extract.data.values.length === 0 ? 'The text states none of these values.' : `${extract.data.values.length} found. Check them before you create the object.`}</p>}</div>
        <ErrorBox error={extract.error} />
      </form>
    </details>
  )
}
