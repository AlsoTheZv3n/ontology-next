import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Plus } from 'lucide-react'
import { useState } from 'react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { showDay, showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { CatalogEntry, Connector, Json, Properties } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Input, Loaded, Page, Select, Table, Textarea } from '@/ui'

interface Connection { id: string; provider: string; providerName: string; status: string; createdBy: string; createdAt: string }

export default function Connectors() {
  const { can } = useSession()
  const [parameters] = useSearchParams()
  const [adding, setAdding] = useState(false)
  const list = useQuery({ queryKey: ['connectors'], queryFn: () => api<Connector[]>('/api/v1/connectors'), refetchInterval: q => q.state.data?.some(c => c.running) ? 3000 : false })
  return (
    <Page title="Data sources" description="Where the objects come from, and whether the deliveries arrive." actions={can('connectors:manage') && <Button kind="primary" onClick={() => setAdding(true)}><Plus size={16} />Add</Button>}>
      {parameters.get('connectionError') && <ErrorBox error={new Error(parameters.get('connectionError')!)} />}
      {parameters.get('connected') && <p role="status" className="rounded-lg bg-success/10 px-4 py-3 text-sm text-success">The account is connected. Add the data source now.</p>}
      <Card padded={false}><Loaded query={list}>{all => all.length === 0 ? <Empty>No data source is set up.</Empty> : <Table head={['Name', 'Kind', 'Becomes', 'Last load', 'Next load', 'State']}>{all.map(c => (
        <tr key={c.id}>
          <td><Link className="font-medium text-blue-300 hover:underline" to={`/connectors/${c.id}`}>{c.displayName || c.apiName}</Link></td>
          <td>{c.connectorType.replaceAll('_', ' ')}</td><td>{c.targetObjectType ?? 'several types'}</td>
          <td className="whitespace-nowrap">{showTime(c.lastSyncedAt)}</td><td className="whitespace-nowrap">{showTime(c.nextRunAt)}</td><td><ConnectorState connector={c} /></td>
        </tr>))}</Table>}</Loaded></Card>
      {adding && <Add onClose={() => setAdding(false)} />}
    </Page>
  )
}

export function ConnectorState({ connector: c }: { connector: Connector }) {
  if (!c.isActive) return <Badge>switched off</Badge>
  if (c.running) return <Badge tone="info">loading</Badge>
  if (c.consecutiveFailures > 0) return <Badge tone="bad">failed {c.consecutiveFailures === 1 ? 'once' : `${c.consecutiveFailures} times`}</Badge>
  if (c.overdueSince) return <Badge tone="warn">overdue since {showTime(c.overdueSince)}</Badge>
  return c.lastSyncedAt ? <Badge tone="good">up to date</Badge> : <Badge>not loaded yet</Badge>
}

function Add({ onClose }: { onClose: () => void }) {
  const catalog = useQuery({ queryKey: ['connector-catalog'], queryFn: () => api<CatalogEntry[]>('/api/v1/connector-catalog') })
  const [entry, setEntry] = useState<CatalogEntry | null>(null)
  if (entry) return <Configure entry={entry} onClose={onClose} />
  return (
    <Dialog title="Add a data source" onClose={onClose}>
      <Loaded query={catalog}>{list => <div className="grid gap-2 sm:grid-cols-2">{list.map(e => (
        <button key={e.id} type="button" disabled={!e.ready} onClick={() => setEntry(e)} className="cursor-pointer rounded-lg border border-outline-variant/40 p-3.5 text-left hover:border-accent disabled:cursor-not-allowed disabled:opacity-50">
          <span className="text-sm font-medium">{e.displayName}</span><span className="mt-1 block text-xs text-on-surface-dim">{e.ready ? e.description : 'The operator has not set up this service yet'}</span>
        </button>))}</div>}</Loaded>
    </Dialog>
  )
}

function Configure({ entry, onClose }: { entry: CatalogEntry; onClose: () => void }) {
  const navigate = useNavigate()
  const queries = useQueryClient()
  const types = useObjectTypes()
  const provider = entry.configSchema.provider
  const several = entry.connectorType === 'PUSH' || entry.connectorType === 'FHIR'
  const connections = useQuery({ queryKey: ['connections'], queryFn: () => api<Connection[]>('/api/v1/connections'), enabled: !!provider })
  const authorize = useMutation({ mutationFn: () => api<{ url: string }>('/api/v1/connections/authorize', { body: { service: provider } }), onSuccess: page => location.assign(page.url) })
  const own = connections.data?.filter(c => c.provider === provider) ?? []
  const create = useMutation({
    mutationFn: async (f: FormData) => {
      const text = (name: string) => String(f.get(name) ?? '').trim()
      let config: Properties = {}
      if (text('advanced')) try { config = JSON.parse(text('advanced')) as Properties } catch { throw new Error('The further settings have to be valid JSON') }
      for (const field of entry.configSchema.fields ?? []) if (text(`config.${field.name}`)) config[field.name] = text(`config.${field.name}`) as Json
      if (provider) config.connectionId = text('connection')
      return api<Connector>('/api/v1/connectors', { body: {
        apiName: text('apiName'), displayName: text('displayName') || null, connectorType: entry.connectorType, targetObjectType: several ? null : text('type'), config,
        syncIntervalCron: text('cron') || null, synthetic: f.get('synthetic') === 'on' || null,
      } })
    },
    onSuccess: c => { queries.invalidateQueries({ queryKey: ['connectors'] }); navigate(`/connectors/${c.id}`) },
  })
  if (provider && connections.data && own.length === 0) {
    return <Dialog title={entry.displayName} onClose={onClose} footer={<Button kind="primary" disabled={authorize.isPending} onClick={() => authorize.mutate()}>Go to {entry.displayName}</Button>}>
      <p className="text-sm">First, give this workspace access to your account. You come back here afterwards.</p><ErrorBox error={authorize.error} /></Dialog>
  }
  return (
    <Dialog title={entry.displayName} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" type="submit" form="connector" disabled={create.isPending}>Add</Button></>}>
      <form id="connector" className="space-y-4" onSubmit={e => { e.preventDefault(); create.mutate(new FormData(e.currentTarget)) }}>
        <Field label="Short name *" hint="Letters, digits, - and _. It cannot be changed later."><Input name="apiName" required pattern="[A-Za-z][A-Za-z0-9_\-]*" maxLength={100} /></Field>
        <Field label="Name"><Input name="displayName" /></Field>
        {!several && <Field label="Each record becomes *"><Select name="type" required>{types.data?.map(t => <option key={t.id} value={t.apiName}>{t.displayName}</option>)}</Select></Field>}
        {provider && <Field label="Account *"><Select name="connection" required>{own.map(c => <option key={c.id} value={c.id}>{c.providerName}, connected by {c.createdBy} on {showDay(c.createdAt)}</option>)}</Select></Field>}
        {entry.configSchema.fields?.map(f => <Field key={f.name} label={f.label + (f.required ? ' *' : '')}><Input name={`config.${f.name}`} type={f.secret ? 'password' : 'text'} autoComplete="off" required={f.required} placeholder={f.placeholder} /></Field>)}
        {entry.connectorType !== 'PUSH' && <Field label="Load at" hint="Cron with six fields in UTC, such as 0 0 6 * * * for every day at 6:00. Leave it empty to load by hand."><Input name="cron" /></Field>}
        {entry.connectorType === 'FHIR' && <label className="flex items-center gap-2 text-sm"><input type="checkbox" name="synthetic" />This server delivers invented data only</label>}
        <Field label="Further settings" hint="As JSON, see docs/connectors.md"><Textarea name="advanced" className="font-mono" /></Field>
      </form>
      <ErrorBox error={create.error} />
    </Dialog>
  )
}
