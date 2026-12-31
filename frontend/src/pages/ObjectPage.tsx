import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Eye, EyeOff, GitFork, Pencil, Trash2 } from 'lucide-react'
import { useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { label, showAmount, showDay, showTime, showValue } from '@/lib/format'
import { api, ApiError, gql } from '@/lib/http'
import { readProperties, useLinkTypes, useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { LinkType, Metric, ObjectItem, ObjectType, Observation, Properties, SourceInfo } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Input, Loaded, Loading, Page, Select, Table, Tabs, Textarea } from '@/ui'
import { Chart } from '@/ui/Chart'
import { PropertyInput } from '@/ui/PropertyInput'

interface Neighbour { id: string; properties: Properties; object: ObjectItem }
interface Lineage { id: string; property: string; oldValue: string | null; newValue: string | null; sourceType: string; sourceName: string | null; changedBy: string; changedAt: string }
interface Overview { metric: Metric; count: number; latest: Observation; stale: boolean }
const TABS = [['details', 'Details'], ['links', 'Links'], ['values', 'Values over time'], ['history', 'History'], ['comments', 'Comments']] as const

/** The data source, or whoever entered the value. */
const author = (l: Lineage) => l.sourceType === 'CONNECTOR' || l.sourceType === 'CDC' ? l.sourceName ?? l.changedBy : l.changedBy

export default function ObjectPage() {
  const { id = '' } = useParams()
  const { can, user } = useSession()
  const navigate = useNavigate()
  const queries = useQueryClient()
  const [tab, setTab] = useState<(typeof TABS)[number][0]>('details')
  const [editing, setEditing] = useState(false)
  const types = useObjectTypes()
  const object = useQuery({ queryKey: ['object', id], queryFn: () => api<ObjectItem>(`/api/v1/objects/${id}`) })
  const lineage = useQuery({ queryKey: ['object', id, 'lineage'], queryFn: () => api<Lineage[]>(`/api/v1/lineage/${id}`), enabled: !!object.data })
  const watchers = useQuery({ queryKey: ['object', id, 'watchers'], queryFn: () => api<string[]>(`/api/v1/objects/${id}/watchers`) })
  const watching = watchers.data?.includes(user.email) ?? false
  const watch = useMutation({ mutationFn: () => api(`/api/v1/objects/${id}/watch`, { method: watching ? 'DELETE' : 'PUT' }), onSuccess: () => queries.invalidateQueries({ queryKey: ['object', id, 'watchers'] }) })
  const remove = useMutation({ mutationFn: () => api(`/api/v1/objects/${id}`, { method: 'DELETE', query: { expectedVersion: object.data?.version } }), onSuccess: () => { queries.invalidateQueries({ queryKey: ['objects'] }); navigate(`/browse/${object.data?.objectType}`) } })

  if (!object.data || !types.data) return <Page title="Object">{object.error || types.error ? <ErrorBox error={object.error ?? types.error} /> : <Loading />}</Page>
  const o = object.data, type = types.data.find(t => t.apiName === o.objectType)
  const origin = new Map<string, Lineage>()
  lineage.data?.forEach(l => { if (!origin.has(l.property)) origin.set(l.property, l) })
  return (
    <Page title={label(o)} description={<><Link className="hover:underline" to={`/browse/${o.objectType}`}>{type?.displayName ?? o.objectType}</Link> · changed {showTime(o.updatedAt ?? o.createdAt)}</>} actions={<>
      <Button onClick={() => watch.mutate()} disabled={watch.isPending}>{watching ? <EyeOff size={16} /> : <Eye size={16} />}{watching ? 'Stop watching' : 'Watch'}</Button>
      <Link to={`/graph/${o.id}`} className="inline-flex h-9 items-center gap-2 rounded-lg bg-surface-high px-3.5 text-sm font-medium hover:bg-surface-highest"><GitFork size={16} />Graph</Link>
      {can('objects:write') && type && <Button onClick={() => setEditing(true)}><Pencil size={16} />Edit</Button>}
      {can('objects:delete') && <Button kind="danger" disabled={remove.isPending} onClick={() => { if (confirm(`Delete ${label(o)}?`)) remove.mutate() }}><Trash2 size={16} />Delete</Button>}
    </>}>
      <ErrorBox error={remove.error ?? watch.error} />
      <Tabs tabs={TABS} value={tab} onChange={setTab} />
      <State object={o} />
      {tab === 'details' && <Card padded={false}><Table head={['Property', 'Value', 'Comes from', 'Since']}>
        {(type?.properties.map(p => [p.apiName, p.displayName] as const) ?? Object.keys(o.properties).map(k => [k, k] as const)).filter(([name]) => name in o.properties).map(([name, title]) => {
          const from = origin.get(name), value = o.properties[name]
          return (
            <tr key={name}>
              <td className="whitespace-nowrap text-on-surface-dim">{title}</td>
              <td className="break-words">{typeof value === 'string' && /^https?:\/\//.test(value) ? <a className="text-blue-300 hover:underline" href={value} target="_blank" rel="noreferrer">{value}</a> : showValue(value)}</td>
              <td className="whitespace-nowrap">{from ? author(from) : '–'}</td>
              <td className="whitespace-nowrap">{showTime(from?.changedAt)}</td>
            </tr>)
        })}</Table></Card>}
      {tab === 'links' && type && <Links object={o} type={type} types={types.data} />}
      {tab === 'values' && <Values object={o} />}
      {tab === 'history' && <History changes={lineage} />}
      {tab === 'comments' && <Comments id={o.id} />}
      {editing && type && <Edit object={o} type={type} onClose={() => setEditing(false)} />}
    </Page>
  )
}

/** The state of an object that has a lifecycle, and the ways out of it. */
function State({ object }: { object: ObjectItem }) {
  const queries = useQueryClient()
  const { can } = useSession()
  const state = useQuery({ queryKey: ['object', object.id, 'state', object.version], queryFn: () => api<{ property: string | null; state: string | null; transitions: { to: string; action?: string }[] }>(`/api/v1/objects/${object.id}/transitions`) })
  const move = useMutation({
    mutationFn: async ({ to, action }: { to: string; action?: string }) => {
      if (!action) return api(`/api/v1/objects/${object.id}/transitions`, { body: { to, expectedVersion: object.version } })
      const { executeAction: done } = await gql<{ executeAction: { status: string; message: string | null } }>('mutation($t: String!, $id: ID!, $p: JSON!) { executeAction(actionType: $t, objectId: $id, params: $p) { status message } }',
        { t: action, id: object.id, p: { [state.data!.property!]: to } })
      if (done.status === 'FAILED') throw new Error(done.message ?? 'The action failed')
      return done.status === 'PENDING_APPROVAL' ? 'Somebody else has to approve this now.' : undefined
    },
    onSuccess: () => { queries.invalidateQueries({ queryKey: ['object', object.id] }); queries.invalidateQueries({ queryKey: ['actions'] }) },
  })
  if (!state.data?.property) return null
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2 text-sm"><span className="text-on-surface-dim">State</span><Badge tone="info">{state.data.state ?? 'none'}</Badge>
        {state.data.transitions.filter(t => can(t.action ? 'actions:execute' : 'objects:write')).map(t => <Button key={t.to} disabled={move.isPending} onClick={() => move.mutate(t)}>to {t.to}</Button>)}
        {typeof move.data === 'string' && <span role="status" className="text-on-surface-dim">{move.data}</span>}</div>
      <ErrorBox error={move.error} />
    </div>
  )
}

function Edit({ object, type, onClose }: { object: ObjectItem; type: ObjectType; onClose: () => void }) {
  const queries = useQueryClient()
  const save = useMutation({
    mutationFn: (form: HTMLFormElement) => Promise.resolve().then(() => api<ObjectItem>(`/api/v1/objects/${object.id}`, { method: 'PATCH', query: { expectedVersion: object.version }, body: readProperties(form, type.properties, object.properties) })),
    onSuccess: () => { queries.invalidateQueries({ queryKey: ['object', object.id] }); queries.invalidateQueries({ queryKey: ['objects'] }); onClose() },
  })
  const outdated = save.error instanceof ApiError && save.error.code === 'CONFLICT'
  return (
    <Dialog title={`Edit ${label(object)}`} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" type="submit" form="edit" disabled={save.isPending}>Save</Button></>}>
      <form id="edit" className="space-y-4" onSubmit={e => { e.preventDefault(); save.mutate(e.currentTarget) }}>
        {type.properties.map(p => <Field key={p.id} label={p.displayName + (p.isRequired ? ' *' : '')} hint={p.description}><PropertyInput property={p} name={p.apiName} value={object.properties[p.apiName]} required={p.isRequired} /></Field>)}
      </form>
      <ErrorBox error={save.error} />
      {outdated && <Button onClick={() => { queries.invalidateQueries({ queryKey: ['object', object.id] }); onClose() }}>Show the current state</Button>}
    </Dialog>
  )
}

function Links({ object, type, types }: { object: ObjectItem; type: ObjectType; types: ObjectType[] }) {
  const linkTypes = useLinkTypes()
  const { can } = useSession()
  const queries = useQueryClient()
  const own = (linkTypes.data ?? []).flatMap(l => [...(l.sourceObjectTypeId === type.id ? [{ link: l, direction: 'OUTGOING' }] : []), ...(l.targetObjectTypeId === type.id ? [{ link: l, direction: 'INCOMING' }] : [])])
  const links = useQuery({
    queryKey: ['object', object.id, 'links', own.map(o => o.link.id + o.direction)], enabled: own.length > 0,
    queryFn: () => gql<{ getObject: Record<string, Neighbour[]> }>(`query($id: ID!) { getObject(id: $id) { ${own.map((o, i) =>
      `l${i}: links(linkType: ${JSON.stringify(o.link.apiName)}, direction: ${o.direction}, limit: 100) { id properties object { id objectType properties version createdAt updatedAt } }`).join(' ')} } }`, { id: object.id }).then(d => d.getObject),
  })
  const remove = useMutation({ mutationFn: (id: string) => api(`/api/v1/links/${id}`, { method: 'DELETE' }), onSuccess: () => queries.invalidateQueries({ queryKey: ['object', object.id, 'links'] }) })
  if (linkTypes.data && own.length === 0) return <Card><Empty>No link type leads to or from {type.displayName}.</Empty></Card>
  const name = (id: string) => types.find(t => t.id === id)?.displayName
  return (
    <div className="space-y-5">
      <ErrorBox error={remove.error} />
      {can('objects:write') && <AddLink object={object} own={own.filter(o => o.direction === 'OUTGOING').map(o => o.link)} types={types} />}
      <Loaded query={links}>{found => <>
        {own.map(({ link, direction }, i) => found[`l${i}`].length > 0 && (
          <Card key={link.id + direction} padded={false} title={`${link.displayName} ${direction === 'OUTGOING' ? '→' : '←'} ${name(direction === 'OUTGOING' ? link.targetObjectTypeId : link.sourceObjectTypeId)}`}>
            <Table head={['Object', ...link.properties.map(p => p.displayName), 'More', '']}>{found[`l${i}`].map(n => (
              <tr key={n.id}>
                <td><Link className="font-medium text-blue-300 hover:underline" to={`/objects/${n.object.id}`}>{label(n.object)}</Link></td>
                {link.properties.map(p => <td key={p.name}>{showValue(n.properties[p.name])}</td>)}
                <td className="max-w-md truncate text-on-surface-dim">{more(n.object)}</td>
                <td className="text-right">{can('objects:write') && <button type="button" aria-label="Remove the link" className="cursor-pointer text-on-surface-dim hover:text-error" onClick={() => remove.mutate(n.id)}><Trash2 size={15} /></button>}</td>
              </tr>))}</Table>
          </Card>))}
        {own.every((_, i) => found[`l${i}`].length === 0) && <Card><Empty>There are no links yet.</Empty></Card>}
      </>}</Loaded>
    </div>
  )
}

/** The other properties in one line; an address of a document becomes a link. */
function more(o: ObjectItem) {
  const address = Object.values(o.properties).find(v => typeof v === 'string' && v.startsWith('https://')) as string | undefined
  const text = Object.entries(o.properties).filter(([, v]) => v !== address && showValue(v) !== label(o)).slice(0, 4).map(([, v]) => showValue(v)).join(' · ')
  return <>{text}{address && <> · <a className="text-blue-300 hover:underline" href={address} target="_blank" rel="noreferrer">document</a></>}</>
}

function AddLink({ object, own, types }: { object: ObjectItem; own: LinkType[]; types: ObjectType[] }) {
  const queries = useQueryClient()
  const [chosen, setChosen] = useState(own[0]?.id ?? '')
  const [text, setText] = useState('')
  const link = own.find(l => l.id === chosen), target = types.find(t => t.id === link?.targetObjectTypeId)
  const property = target?.properties.find(p => ['name', 'title', 'familyName'].includes(p.apiName)) ?? target?.properties.find(p => p.dataType === 'STRING')
  const found = useQuery({
    queryKey: ['objects', target?.apiName, 'pick', text], enabled: !!target && !!property && text.length > 1,
    queryFn: () => gql<{ searchObjects: { items: ObjectItem[] } }>('query($t: String!, $f: [FilterInput!]) { searchObjects(objectType: $t, filter: $f, pagination: {limit: 8}) { items { id objectType properties version createdAt updatedAt } } }',
      { t: target!.apiName, f: [{ property: property!.apiName, operator: 'CONTAINS', value: text }] }).then(d => d.searchObjects.items),
  })
  const add = useMutation({
    mutationFn: (targetId: string) => api('/api/v1/links', { body: { linkType: link!.apiName, sourceId: object.id, targetId } }),
    onSuccess: () => { setText(''); queries.invalidateQueries({ queryKey: ['object', object.id, 'links'] }) },
  })
  if (own.length === 0) return null
  return (
    <Card title="Add a link">
      <div className="flex flex-wrap items-end gap-2">
        <Field label="Link"><Select value={chosen} onChange={e => setChosen(e.target.value)} className="w-56">{own.map(l => <option key={l.id} value={l.id}>{l.displayName}</option>)}</Select></Field>
        <Field label={`${target?.displayName ?? 'Object'} with ${property?.displayName ?? 'text'}`}><Input value={text} onChange={e => setText(e.target.value)} className="w-64" /></Field>
      </div>
      {text.length > 1 && <div className="mt-3 flex flex-wrap gap-2">{found.data?.length === 0 && <span className="text-sm text-on-surface-dim">Nothing found</span>}
        {found.data?.map(o => <Button key={o.id} disabled={add.isPending} onClick={() => add.mutate(o.id)}>{label(o)}</Button>)}</div>}
      <div className="mt-3"><ErrorBox error={add.error} /></div>
    </Card>
  )
}

function Values({ object }: { object: ObjectItem }) {
  const overview = useQuery({ queryKey: ['object', object.id, 'metrics'], queryFn: () => api<Overview[]>(`/api/v1/objects/${object.id}/metrics`) })
  const [chosen, setChosen] = useState<string | null>(null)
  return (
    <Loaded query={overview}>{list => {
      if (list.length === 0) return <Card><Empty>There are no values over time for this object.</Empty></Card>
      const current = list.find(m => m.metric.apiName === chosen) ?? list.reduce((most, m) => m.count > most.count ? m : most)
      return (
        <div className="grid gap-5 lg:grid-cols-[320px_1fr]">
          <Card title="Last values" padded={false}>
            <ul className="divide-y divide-outline-variant/15">{list.map(m => (
              <li key={m.metric.apiName}><button type="button" onClick={() => setChosen(m.metric.apiName)} className={`w-full cursor-pointer px-5 py-3 text-left hover:bg-surface-container ${m === current ? 'bg-surface-container' : ''}`}>
                <span className="flex items-baseline justify-between gap-3"><span className="text-sm">{m.metric.displayName}</span><span className="whitespace-nowrap font-medium tabular-nums">{showAmount(m.latest)}</span></span>
                <span className="mt-0.5 flex items-center gap-2 text-xs text-on-surface-dim">{showDay(m.latest.end)} · {m.latest.source ?? 'entered here'}{m.stale && <Badge tone="warn">old</Badge>}</span>
              </button></li>))}</ul>
          </Card>
          <Series key={current.metric.apiName} id={object.id} metric={current.metric} latest={current.latest} />
        </div>)
    }}</Loaded>
  )
}

function Series({ id, metric, latest }: { id: string; metric: Metric; latest: Observation }) {
  const [frequency, setFrequency] = useState(latest.frequency ?? '')
  const [history, setHistory] = useState(false)
  const read = (all: boolean) => api<{ values: Observation[] }>(`/api/v1/objects/${id}/observations`, { query: { metric: metric.apiName, frequency, latest: 400, history: all || undefined } }).then(r => r.values)
  const values = useQuery({ queryKey: ['object', id, 'values', metric.apiName, frequency], queryFn: () => read(false) })
  const all = useQuery({ queryKey: ['object', id, 'values', metric.apiName, frequency, 'all'], queryFn: () => read(true), enabled: history })
  const sources = useQuery({ queryKey: ['sources'], queryFn: () => api<SourceInfo[]>('/api/v1/sources') })
  const name = (source: string | null) => sources.data?.find(s => s.name === source)?.displayName ?? source ?? 'entered here'
  const earlier = history ? (all.data ?? []).filter(v => v.supersededAt) : []
  return (
    <Card title={metric.displayName} padded={false} actions={<>
      <label className="flex items-center gap-2 text-xs text-on-surface-variant"><input type="checkbox" checked={history} onChange={e => setHistory(e.target.checked)} />Show replaced values</label>
      <Select aria-label="Frequency" className="w-36" value={frequency} onChange={e => setFrequency(e.target.value)}><option value="">All periods</option>{['DAILY', 'WEEKLY', 'MONTHLY', 'QUARTERLY', 'YEARLY'].map(f => <option key={f} value={f}>{f.toLowerCase()}</option>)}</Select>
    </>}>
      <Loaded query={values}>{list => list.length === 0 ? <Empty>No values for these periods.</Empty> : <>
        <div className="px-5 pt-5">{metric.description && <p className="mb-3 text-sm text-on-surface-dim">{metric.description}</p>}<Chart values={list} earlier={earlier} title={`${metric.displayName} over time`} /></div>
        <Table head={['Period', 'Value', 'Source', 'Reference', 'Published']}>{[...(history ? all.data ?? list : list)].reverse().slice(0, 60).map((v, i) => (
          <tr key={i} className={v.supersededAt ? 'text-on-surface-dim line-through decoration-outline' : ''}>
            <td className="whitespace-nowrap">{v.start ? `${showDay(v.start)} to ${showDay(v.end)}` : showDay(v.end)}</td><td className="whitespace-nowrap tabular-nums">{showAmount(v)}</td><td>{name(v.source)}</td><td>{v.reference ?? '–'}</td><td className="whitespace-nowrap">{showDay(v.knownFrom)}</td>
          </tr>))}</Table></>}</Loaded>
    </Card>
  )
}

/** Of a value that names a person, only a hash is kept. */
const recorded = (value: string | null) => value === null ? '–' : /^hash:[\w-]{22}$/.test(value) ? <span className="italic text-on-surface-dim" title={value}>not kept</span> : value

function History({ changes }: { changes: { data: Lineage[] | undefined; error: unknown; isPending: boolean } }) {
  return <Card padded={false}><Loaded query={changes}>{list => list.length === 0 ? <Empty>No change was recorded.</Empty> : <Table head={['When', 'Property', 'Before', 'After', 'By']}>{list.slice(0, 200).map(c => (
    <tr key={c.id}><td className="whitespace-nowrap">{showTime(c.changedAt)}</td><td>{c.property}</td><td className="max-w-xs break-words text-on-surface-dim">{recorded(c.oldValue)}</td><td className="max-w-xs break-words">{recorded(c.newValue)}</td><td>{author(c)}</td></tr>))}</Table>}</Loaded></Card>
}

function Comments({ id }: { id: string }) {
  const queries = useQueryClient()
  const { can } = useSession()
  const [text, setText] = useState('')
  const comments = useQuery({ queryKey: ['object', id, 'comments'], queryFn: () => api<{ id: string; author: string; content: string; createdAt: string }[]>(`/api/v1/objects/${id}/comments`) })
  const send = useMutation({ mutationFn: () => api(`/api/v1/objects/${id}/comments`, { body: { content: text } }), onSuccess: () => { setText(''); queries.invalidateQueries({ queryKey: ['object', id, 'comments'] }) } })
  return (
    <Card>
      <Loaded query={comments}>{list => <ul className="space-y-4">{list.map(c => <li key={c.id}><p className="text-xs text-on-surface-dim">{c.author} · {showTime(c.createdAt)}</p><p className="mt-0.5 whitespace-pre-wrap text-sm">{c.content}</p></li>)}</ul>}</Loaded>
      {can('comments:write') && <form className="mt-5 space-y-3" onSubmit={e => { e.preventDefault(); if (text.trim()) send.mutate() }}>
        <Field label="Comment" hint="Mention someone with @ and their e-mail address"><Textarea value={text} onChange={e => setText(e.target.value)} rows={3} /></Field>
        <ErrorBox error={send.error} /><Button type="submit" kind="primary" disabled={send.isPending || !text.trim()}>Send</Button>
      </form>}
    </Card>
  )
}
