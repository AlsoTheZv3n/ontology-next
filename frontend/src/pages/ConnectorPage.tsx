import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { useNavigate, useParams } from 'react-router-dom'
import { showNumber, showTime, showValue } from '@/lib/format'
import { api } from '@/lib/http'
import { useSession } from '@/lib/session'
import type { Connector, RejectedRecord, SyncRun } from '@/lib/types'
import { Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, StatusBadge, Table } from '@/ui'
import { ConnectorState } from './Connectors'

export default function ConnectorPage() {
  const { id = '' } = useParams()
  const { can } = useSession()
  const navigate = useNavigate()
  const queries = useQueryClient()
  const manage = can('connectors:manage')
  const [tested, setTested] = useState<{ success: boolean; message: string } | null>(null)
  const refresh = () => { queries.invalidateQueries({ queryKey: ['connector', id] }); queries.invalidateQueries({ queryKey: ['connectors'] }) }
  const source = useQuery({ queryKey: ['connector', id], queryFn: () => api<Connector>(`/api/v1/connectors/${id}`) })
  const runs = useQuery({
    queryKey: ['connector', id, 'runs'], queryFn: () => api<SyncRun[]>(`/api/v1/connectors/${id}/runs`),
    refetchInterval: q => { const busy = q.state.data?.some(r => r.status === 'QUEUED' || r.status === 'RUNNING'); return busy ? 2000 : false },
  })
  const rejected = useQuery({ queryKey: ['connector', id, 'rejected', runs.data?.[0]?.id, runs.data?.[0]?.status], queryFn: () => api<RejectedRecord[]>(`/api/v1/connectors/${id}/rejected-records`), enabled: manage && !!runs.data })
  const sync = useMutation({ mutationFn: (full: boolean) => api(`/api/v1/connectors/${id}/sync`, { body: { full, allowMassDelete: false } }), onSuccess: refresh })
  const test = useMutation({ mutationFn: () => api<{ success: boolean; message: string }>(`/api/v1/connectors/${id}/test`, { method: 'POST' }), onSuccess: setTested })
  const change = useMutation({ mutationFn: (body: object) => api(`/api/v1/connectors/${id}`, { method: 'PATCH', body }), onSuccess: refresh })
  const remove = useMutation({ mutationFn: () => api(`/api/v1/connectors/${id}`, { method: 'DELETE' }), onSuccess: () => { queries.invalidateQueries({ queryKey: ['connectors'] }); navigate('/connectors') } })
  if (!source.data) return <Page title="Data source"><Loaded query={source}>{() => null}</Loaded></Page>
  const c = source.data
  return (
    <Page title={c.displayName || c.apiName} description={<>{c.connectorType.replaceAll('_', ' ')} · {c.targetObjectType ?? 'several types'} · <ConnectorState connector={c} /></>} actions={manage && <>
      {c.connectorType !== 'PUSH' && <><Button disabled={test.isPending} onClick={() => test.mutate()}>Test</Button><Button disabled={sync.isPending} onClick={() => sync.mutate(true)}>Load everything again</Button>
        <Button kind="primary" disabled={sync.isPending || !c.isActive} onClick={() => sync.mutate(false)}>Load now</Button></>}
      <Button onClick={() => change.mutate({ isActive: !c.isActive })}>{c.isActive ? 'Switch off' : 'Switch on'}</Button>
      <Button kind="danger" onClick={() => { if (confirm(`Remove ${c.displayName || c.apiName}? The objects stay.`)) remove.mutate() }}>Remove</Button>
    </>}>
      <ErrorBox error={sync.error ?? test.error ?? change.error ?? remove.error} />
      {tested && (tested.success ? <p role="status" className="rounded-lg bg-success/10 px-4 py-3 text-sm text-success">{tested.message}</p> : <ErrorBox error={new Error(tested.message)} />)}
      <Card title="Loads" padded={false}><Loaded query={runs}>{list => list.length === 0 ? <Empty>Nothing was loaded yet.</Empty> : <Table head={['Started', 'State', 'Read', 'New', 'Changed', 'Unchanged', 'Deleted', 'Rejected', 'By']}>{list.map(r => (
        <tr key={r.id} className="tabular-nums"><td className="whitespace-nowrap">{showTime(r.startedAt ?? r.createdAt)}</td><td><StatusBadge status={r.status} />{r.error && <p className="mt-1 max-w-sm text-xs text-error">{r.error}</p>}</td>
          {[r.read, r.created, r.updated, r.unchanged, r.deleted, r.rejected].map((n, i) => <td key={i}>{showNumber(n)}</td>)}<td>{r.requestedBy}</td></tr>))}</Table>}</Loaded></Card>
      {rejected.data && rejected.data.length > 0 && <Card title="Rejected records" padded={false}><Table head={['Record', 'Reasons', 'Content']}>{rejected.data.map(r => (
        <tr key={r.id}><td>{r.externalId ?? '–'}</td><td>{r.reasons.map((v, i) => <p key={i}>{v.field} {v.message}</p>)}</td><td className="max-w-md truncate font-mono text-xs text-on-surface-dim">{showValue(r.record)}</td></tr>))}</Table></Card>}
      {manage && <Card title="Schedule and terms">
        <form className="flex flex-wrap items-end gap-3" onSubmit={e => {
          e.preventDefault(); const f = new FormData(e.currentTarget), hours = String(f.get('hours'))
          change.mutate({ syncIntervalCron: f.get('cron'), terms: { attribution: f.get('attribution'), url: c.terms.url, expectedIntervalHours: hours ? Number(hours) : null } })
        }}>
          {c.connectorType !== 'PUSH' && <Field label="Load at (cron, UTC)"><Input name="cron" defaultValue={c.syncIntervalCron ?? ''} className="w-44" /></Field>}
          <Field label="Warn after hours without a delivery"><Input name="hours" type="number" min={1} defaultValue={c.terms.expectedIntervalHours ?? ''} className="w-32" /></Field>
          <Field label="Text next to the data"><Input name="attribution" defaultValue={c.terms.attribution ?? ''} className="w-96" /></Field>
          <Button type="submit" disabled={change.isPending}>Save</Button>
        </form></Card>}
      <Card title="Settings"><pre className="overflow-x-auto text-xs text-on-surface-variant">{JSON.stringify(c.config, null, 2)}</pre></Card>
    </Page>
  )
}
