import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Plus } from 'lucide-react'
import { useState } from 'react'
import { api } from '@/lib/http'
import { useComputed, useLinkTypes, useMetrics, useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { Json, Lifecycle, ObjectType } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Input, Loaded, Page, Select, Table, Tabs, Textarea } from '@/ui'

interface Template { id: string; version: number; name: string; description: string; category: string; objectTypes: number; linkTypes: number; metrics: number; installedVersion: number | null }
const TYPES = ['STRING', 'INTEGER', 'DECIMAL', 'FLOAT', 'BOOLEAN', 'DATE', 'DATETIME', 'ENUM', 'GEO_POINT', 'CODED', 'QUANTITY', 'JSON', 'ARRAY']
const SENSITIVITIES = [['NONE', 'no protection'], ['IDENTIFYING', 'names a person'], ['CLINICAL', 'about health']] as const
const CARDINALITIES = ['MANY_TO_MANY', 'ONE_TO_MANY', 'MANY_TO_ONE', 'ONE_TO_ONE']
const NAME = '[A-Za-z][A-Za-z0-9_]*'
const words = (s: string) => s.replaceAll('_', ' ').toLowerCase()

export default function Schema() {
  const { can } = useSession()
  const [tab, setTab] = useState<'types' | 'links' | 'metrics' | 'templates'>('types')
  return (
    <Page title="Schema" description="Which kinds of objects there are, what they consist of and how they are linked.">
      <Tabs tabs={[['types', 'Object types'], ['links', 'Links'], ['metrics', 'Metrics'], ['templates', 'Templates']]} value={tab} onChange={setTab} />
      {tab === 'types' && <Types write={can('schema:write')} />}
      {tab === 'links' && <Links write={can('schema:write')} />}
      {tab === 'metrics' && <Metrics />}
      {tab === 'templates' && <Templates write={can('schema:write')} />}
    </Page>
  )
}

function useSchemaChange<T>(change: (input: T) => Promise<unknown>, done?: () => void) {
  const queries = useQueryClient()
  return useMutation({ mutationFn: change, onSuccess: () => { queries.invalidateQueries({ queryKey: ['schema'] }); done?.() } })
}

function Types({ write }: { write: boolean }) {
  const types = useObjectTypes()
  const [creating, setCreating] = useState(false)
  const [chosen, setChosen] = useState<string | null>(null)
  return (
    <Loaded query={types}>{list => {
      const type = list.find(t => t.id === chosen) ?? list[0]
      return <>
        {write && <Button kind="primary" onClick={() => setCreating(true)}><Plus size={16} />New object type</Button>}
        {!type ? <Card><Empty>There are no object types yet. A template is a quick start.</Empty></Card> : <div className="grid gap-5 lg:grid-cols-[260px_1fr]">
          <Card padded={false}><ul>{list.map(t => <li key={t.id}><button type="button" onClick={() => setChosen(t.id)} className={`w-full cursor-pointer px-5 py-2.5 text-left text-sm hover:bg-surface-container ${t === type ? 'bg-surface-container font-medium' : ''}`}>{t.displayName}</button></li>)}</ul></Card>
          <div className="space-y-5"><TypeCard key={type.id} type={type} write={write} /><States key={`s${type.id}`} type={type} write={write} /></div>
        </div>}
        {creating && <NewType onClose={() => setCreating(false)} />}
      </>
    }}</Loaded>
  )
}

function TypeCard({ type, write }: { type: ObjectType; write: boolean }) {
  const add = useSchemaChange((f: FormData) => api(`/api/v1/ontology/object-types/${type.id}/properties`, { body: property(f) }))
  const remove = useSchemaChange((id: string) => api(`/api/v1/ontology/object-types/${type.id}/properties/${id}`, { method: 'DELETE' }))
  const retire = useSchemaChange(() => api(`/api/v1/ontology/object-types/${type.id}`, { method: 'DELETE' }))
  const protect = useSchemaChange((p: { id: string; sensitivity: string }) => api(`/api/v1/ontology/object-types/${type.id}/properties/${p.id}/sensitivity`, { method: 'PUT', body: { sensitivity: p.sensitivity } }))
  const computed = useComputed()
  const formulas = new Map(computed.data?.map(c => [c.propertyId, c.formula]))
  const [calculating, setCalculating] = useState<{ id: string; displayName: string } | null>(null)
  const calculate = useSchemaChange((p: { id: string; formula: string }) => api(`/api/v1/ontology/object-types/${type.id}/properties/${p.id}/formula`, { method: 'PUT', body: { formula: p.formula.trim() || null } }), () => setCalculating(null))
  return (
    <Card title={<>{type.displayName} <span className="font-mono text-xs font-normal text-on-surface-dim">{type.apiName}</span></>} padded={false} actions={write && <Button kind="danger" onClick={() => { if (confirm(`Retire ${type.displayName}? Its objects stay, but no new ones can be added.`)) retire.mutate(undefined) }}>Retire</Button>}>
      {type.description && <p className="px-5 pt-4 text-sm text-on-surface-dim">{type.description}</p>}
      <Table head={['Property', 'Name in the API', 'Type', '', '']}>{type.properties.map(p => (
        <tr key={p.id}><td title={p.description ?? undefined}>{p.displayName}</td><td className="font-mono text-xs">{p.apiName}</td><td>{words(p.dataType)}{p.unit && `, ${p.unit}`}{p.enumValues && p.enumValues.length > 0 && <p className="max-w-xs text-xs text-on-surface-dim">{p.enumValues.join(', ')}</p>}{formulas.has(p.id) && <p className="max-w-xs break-words font-mono text-xs text-on-surface-dim">= {formulas.get(p.id)}</p>}</td>
          <td className="space-x-1">{p.isPrimaryKey && <Badge tone="info">identifies</Badge>}{p.isRequired && <Badge>required</Badge>}{write ? <Select aria-label={`Protection of ${p.displayName}`} className="w-auto py-1 text-xs" value={p.sensitivity} disabled={protect.isPending} onChange={e => protect.mutate({ id: p.id, sensitivity: e.target.value })}>
            {SENSITIVITIES.map(([value, label]) => <option key={value} value={value}>{label}</option>)}</Select> : p.sensitivity !== 'NONE' && <Badge tone="warn">{words(p.sensitivity)}</Badge>}</td>
          <td className="whitespace-nowrap text-right">{write && <>{!p.isRequired && !p.isPrimaryKey && <Button kind="ghost" aria-label={`Formula of ${p.displayName}`} onClick={() => setCalculating(p)}>Formula</Button>}
            <Button kind="ghost" onClick={() => { if (confirm(`Remove ${p.displayName}?`)) remove.mutate(p.id) }}>Remove</Button></>}</td></tr>))}</Table>
      {calculating && <Dialog title={`Calculate ${calculating.displayName}`} onClose={() => setCalculating(null)} footer={<><Button onClick={() => setCalculating(null)}>Cancel</Button><Button kind="primary" type="submit" form="formula" disabled={calculate.isPending}>Save</Button></>}>
        <form id="formula" onSubmit={e => { e.preventDefault(); calculate.mutate({ id: calculating.id, formula: String(new FormData(e.currentTarget).get('formula')) }) }}>
          <Field label="Formula" hint="Reads other properties by their names in the API, such as revenue - costs. Leave it empty to enter the value by hand."><Textarea name="formula" rows={3} spellCheck={false} className="font-mono text-xs" defaultValue={formulas.get(calculating.id) ?? ''} /></Field></form>
        <ErrorBox error={calculate.error} /></Dialog>}
      <div className="space-y-3 border-t border-outline-variant/20 p-5"><ErrorBox error={add.error ?? remove.error ?? retire.error ?? protect.error} />
        {write && <form onSubmit={e => { e.preventDefault(); add.mutate(new FormData(e.currentTarget)) }}><PropertyFields /><Button type="submit" className="mt-3" disabled={add.isPending}>Add property</Button></form>}</div>
    </Card>
  )
}

/** The lifecycle of a type, in the form of docs/lifecycle.md. */
function States({ type, write }: { type: ObjectType; write: boolean }) {
  const path = `/api/v1/ontology/object-types/${type.id}/lifecycle`
  const states = type.properties.find(p => p.dataType === 'ENUM')
  const [text, setText] = useState<string | null>(null)
  const lifecycle = useQuery({ queryKey: ['schema', 'lifecycle', type.id], queryFn: () => api<Lifecycle | undefined>(path).then(l => l ?? null) })
  const save = useSchemaChange((body: string) => {
    let parsed: Json
    try { parsed = JSON.parse(body) as Json } catch { return Promise.reject(new Error('This has to be valid JSON')) }
    return api(path, { method: 'PUT', body: parsed })
  }, () => setText(null))
  const remove = useSchemaChange(() => api(path, { method: 'DELETE' }))
  const values = states?.enumValues ?? []
  if (!states || (!write && !lifecycle.data)) return null
  const proposal = { property: states.apiName, initial: values[0], transitions: values.slice(1).map((to, i) => ({ from: values[i], to })) }
  return (
    <Card title="States" padded={false} actions={write && lifecycle.data !== undefined && <><Button onClick={() => setText(JSON.stringify(lifecycle.data ?? proposal, null, 2))}>{lifecycle.data ? 'Change' : 'Define'}</Button>
      {lifecycle.data && <Button onClick={() => { if (confirm('Let every change of the state through?')) remove.mutate(undefined) }}>Remove</Button>}</>}>
      <Loaded query={lifecycle}>{l => !l ? <Empty>Objects can go from every state to every other.</Empty> : <Table head={['From', 'To', 'Through']}>
        <tr><td className="text-on-surface-dim">new</td><td>{l.initial}</td><td>–</td></tr>
        {l.transitions.map(t => <tr key={`${t.from}-${t.to}`}><td>{t.from}</td><td>{t.to}</td><td>{t.action ?? 'a change'}</td></tr>)}</Table>}</Loaded>
      {remove.error && <div className="p-5"><ErrorBox error={remove.error} /></div>}
      {text !== null && <Dialog title={`States of ${type.displayName}`} onClose={() => setText(null)} footer={<><Button onClick={() => setText(null)}>Cancel</Button><Button kind="primary" disabled={save.isPending} onClick={() => save.mutate(text)}>Save</Button></>}>
        <Field label="Definition" hint="Described in docs/lifecycle.md"><Textarea rows={16} spellCheck={false} className="font-mono text-xs" value={text} onChange={e => setText(e.target.value)} /></Field><ErrorBox error={save.error} /></Dialog>}
    </Card>
  )
}

function PropertyFields() {
  const [type, setType] = useState('STRING')
  return (
    <div className="flex flex-wrap items-end gap-2">
      <Field label="Name"><Input name="displayName" required className="w-40" /></Field>
      <Field label="Name in the API"><Input name="apiName" required pattern={NAME} className="w-40 font-mono" /></Field>
      <Field label="Type"><Select name="dataType" className="w-32" value={type} onChange={e => setType(e.target.value)}>{TYPES.map(t => <option key={t} value={t}>{words(t)}</option>)}</Select></Field>
      {type === 'ENUM' && <Field label="Values, with commas"><Input name="enumValues" required className="w-56" /></Field>}
      {['INTEGER', 'DECIMAL', 'FLOAT'].includes(type) && <Field label="Unit"><Input name="unit" className="w-24" /></Field>}
      <Field label="Protection"><Select name="sensitivity" className="w-40">{SENSITIVITIES.map(([value, label]) => <option key={value} value={value}>{label}</option>)}</Select></Field>
      <label className="flex h-9 items-center gap-1.5 text-sm"><input type="checkbox" name="isRequired" />required</label>
      <label className="flex h-9 items-center gap-1.5 text-sm"><input type="checkbox" name="isPrimaryKey" />identifies the object</label>
    </div>
  )
}

function property(f: FormData) {
  const values = String(f.get('enumValues') ?? '').split(',').map(v => v.trim()).filter(Boolean)
  return { displayName: f.get('displayName'), apiName: f.get('apiName'), dataType: f.get('dataType'), isRequired: f.get('isRequired') === 'on', isPrimaryKey: f.get('isPrimaryKey') === 'on', isIndexed: false, unit: f.get('unit') || null, enumValues: values.length > 0 ? values : null, sensitivity: f.get('sensitivity') }
}

function NewType({ onClose }: { onClose: () => void }) {
  const create = useSchemaChange((f: FormData) => api('/api/v1/ontology/object-types', { body: { displayName: f.get('typeName'), apiName: f.get('typeApiName'), description: f.get('description') || null, properties: [property(f)] } }), onClose)
  return (
    <Dialog title="New object type" onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" type="submit" form="type" disabled={create.isPending}>Create</Button></>}>
      <form id="type" className="space-y-4" onSubmit={e => { e.preventDefault(); create.mutate(new FormData(e.currentTarget)) }}>
        <Field label="Name *"><Input name="typeName" required /></Field><Field label="Name in the API *" hint="Such as SalesOrder. It cannot be changed later."><Input name="typeApiName" required pattern={NAME} className="font-mono" /></Field><Field label="Description"><Input name="description" /></Field>
        <p className="pt-2 text-xs font-medium text-on-surface-variant">Its first property; more can be added afterwards</p><PropertyFields />
      </form><ErrorBox error={create.error} />
    </Dialog>
  )
}

function Links({ write }: { write: boolean }) {
  const types = useObjectTypes(), links = useLinkTypes()
  const create = useSchemaChange((f: FormData) => api('/api/v1/ontology/link-types', { body: { displayName: f.get('displayName'), apiName: f.get('apiName'), sourceObjectTypeId: f.get('source'), targetObjectTypeId: f.get('target'), cardinality: f.get('cardinality'), properties: [] } }))
  const remove = useSchemaChange((id: string) => api(`/api/v1/ontology/link-types/${id}`, { method: 'DELETE' }))
  const name = (id: string) => types.data?.find(t => t.id === id)?.displayName ?? '–'
  const options = types.data?.map(t => <option key={t.id} value={t.id}>{t.displayName}</option>)
  return (
    <Card padded={false}>
      <Loaded query={links}>{list => list.length === 0 ? <Empty>There are no link types.</Empty> : <Table head={['From', 'Link', 'To', 'How many', '']}>{list.map(l => (
        <tr key={l.id}><td>{name(l.sourceObjectTypeId)}</td><td>{l.displayName} <span className="font-mono text-xs text-on-surface-dim">{l.apiName}</span></td><td>{name(l.targetObjectTypeId)}</td><td>{words(l.cardinality)}</td>
          <td className="text-right">{write && <Button kind="ghost" onClick={() => { if (confirm(`Remove ${l.displayName} and all links of this kind?`)) remove.mutate(l.id) }}>Remove</Button>}</td></tr>))}</Table>}</Loaded>
      {write && <form className="flex flex-wrap items-end gap-2 border-t border-outline-variant/20 p-5" onSubmit={e => { e.preventDefault(); create.mutate(new FormData(e.currentTarget)) }}>
        <Field label="From"><Select name="source" className="w-40">{options}</Select></Field><Field label="Name"><Input name="displayName" required className="w-40" /></Field><Field label="Name in the API"><Input name="apiName" required pattern={NAME} className="w-40 font-mono" /></Field>
        <Field label="To"><Select name="target" className="w-40">{options}</Select></Field><Field label="How many"><Select name="cardinality" className="w-40">{CARDINALITIES.map(c => <option key={c} value={c}>{words(c)}</option>)}</Select></Field><Button type="submit" disabled={create.isPending}>Add</Button></form>}
      {(create.error || remove.error) && <div className="px-5 pb-5"><ErrorBox error={create.error ?? remove.error} /></div>}
    </Card>
  )
}

function Metrics() {
  const metrics = useMetrics()
  return <Card padded={false}><Loaded query={metrics}>{list => list.length === 0 ? <Empty>No metrics are defined.</Empty> : <Table head={['Metric', 'Name in the API', 'Of', 'Counts', 'How often']}>{list.map(m => (
    <tr key={m.apiName}><td title={m.description}>{m.displayName}</td><td className="font-mono text-xs">{m.apiName}</td><td>{m.objectType ?? 'any type'}</td><td>{m.monetary ? 'money' : ''} {m.unit}</td><td>{m.frequency?.toLowerCase() ?? '–'}</td></tr>))}</Table>}</Loaded></Card>
}

function Templates({ write }: { write: boolean }) {
  const templates = useQuery({ queryKey: ['schema', 'templates'], queryFn: () => api<Template[]>('/api/v1/templates') })
  const install = useSchemaChange((id: string) => api(`/api/v1/templates/${id}/install`, { method: 'POST' }))
  return <>
    <ErrorBox error={install.error} />
    <Loaded query={templates}>{list => <div className="grid gap-4 md:grid-cols-2">{list.map(t => (
      <Card key={t.id} title={t.name} actions={t.installedVersion !== null && <Badge tone="good">installed</Badge>}>
        <p className="text-sm text-on-surface-dim">{t.description}</p><p className="mt-2 text-xs text-on-surface-dim">{t.objectTypes} object types, {t.linkTypes} links, {t.metrics} metrics</p>
        {write && (t.installedVersion === null || t.installedVersion < t.version) && <Button className="mt-4" kind="primary" disabled={install.isPending} onClick={() => install.mutate(t.id)}>{t.installedVersion === null ? 'Install' : 'Update'}</Button>}
      </Card>))}</div>}</Loaded>
  </>
}
