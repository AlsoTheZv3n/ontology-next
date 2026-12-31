import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { showTime, showValue, triggerText } from '@/lib/format'
import { api } from '@/lib/http'
import { useSession } from '@/lib/session'
import type { WorkflowDefinition, WorkflowRun } from '@/lib/types'
import { Badge, Button, Card, Empty, ErrorBox, Loaded, Page, StatusBadge, Table } from '@/ui'
import { WorkflowEditor } from './Workflows'

const busy = (r?: WorkflowRun) => !!r && ['QUEUED', 'RUNNING', 'WAITING'].includes(r.status)

export default function WorkflowPage() {
  const { id = '', run: chosen } = useParams()
  const { can } = useSession()
  const navigate = useNavigate()
  const queries = useQueryClient()
  const manage = can('workflows:manage')
  const [editing, setEditing] = useState(false)
  const workflow = useQuery({ queryKey: ['workflows', id], queryFn: () => api<WorkflowDefinition>(`/api/v1/workflows/${id}`) })
  const runs = useQuery({ queryKey: ['workflows', id, 'runs'], queryFn: () => api<WorkflowRun[]>(`/api/v1/workflows/${id}/runs`), refetchInterval: q => q.state.data?.some(busy) ? 2000 : false })
  const run = useQuery({ queryKey: ['workflows', id, 'run', chosen], enabled: !!chosen, queryFn: () => api<WorkflowRun>(`/api/v1/workflows/runs/${chosen}`), refetchInterval: q => busy(q.state.data) ? 1500 : false })
  const start = useMutation({ mutationFn: () => api<WorkflowRun>(`/api/v1/workflows/${id}/trigger`, { body: {} }), onSuccess: r => { queries.invalidateQueries({ queryKey: ['workflows', id] }); navigate(`/workflows/${id}/runs/${r.id}`) } })
  const cancel = useMutation({ mutationFn: () => api(`/api/v1/workflows/runs/${chosen}/cancel`, { method: 'POST' }), onSuccess: () => queries.invalidateQueries({ queryKey: ['workflows', id] }) })
  const remove = useMutation({ mutationFn: () => api(`/api/v1/workflows/${id}`, { method: 'DELETE' }), onSuccess: () => { queries.invalidateQueries({ queryKey: ['workflows'] }); navigate('/workflows') } })
  if (!workflow.data) return <Page title="Workflow"><Loaded query={workflow}>{() => null}</Loaded></Page>
  const w = workflow.data
  return (
    <Page title={w.name} description={<>{w.description} Starts {triggerText(w.trigger)}. {!w.active && <Badge>switched off</Badge>}</>} actions={manage && <>
      <Button onClick={() => setEditing(true)}>Change</Button><Button kind="danger" onClick={() => { if (confirm(`Delete ${w.name}?`)) remove.mutate() }}>Delete</Button>
      <Button kind="primary" disabled={start.isPending} onClick={() => start.mutate()}>Start now</Button></>}>
      <ErrorBox error={start.error ?? cancel.error ?? remove.error} />
      {chosen && <Card title="Run" padded={false} actions={manage && busy(run.data) && <Button onClick={() => cancel.mutate()}>Cancel</Button>}><Loaded query={run}>{r => <>
        <p className="flex flex-wrap items-center gap-3 px-5 py-4 text-sm"><StatusBadge status={r.status} />started {showTime(r.startedAt ?? r.createdAt)}{r.resumeAt && `, continues ${showTime(r.resumeAt)}`}</p>
        {r.error && <div className="px-5 pb-4"><ErrorBox error={new Error(r.error)} /></div>}
        {r.results.length === 0 ? <Empty>No step has finished yet.</Empty> : <Table head={['Step', 'Kind', 'State', 'Attempts', 'Duration', 'Result']}>{r.results.map((s, i) => (
          <tr key={i}><td>{s.step}</td><td>{s.type}</td><td><StatusBadge status={s.status === 'OK' ? 'SUCCESS' : s.status} /></td><td>{s.attempts}</td><td className="whitespace-nowrap">{s.durationMs} ms</td><td className="max-w-md break-words font-mono text-xs">{s.error ?? showValue(s.output)}</td></tr>))}</Table>}</>}</Loaded></Card>}
      <Card title="Runs" padded={false}><Loaded query={runs}>{list => list.length === 0 ? <Empty>It has not run yet.</Empty> : <Table head={['Started', 'State', 'By', 'Finished']}>{list.map(r => (
        <tr key={r.id}><td><Link className="text-blue-300 hover:underline" to={`/workflows/${id}/runs/${r.id}`}>{showTime(r.startedAt ?? r.createdAt)}</Link></td><td><StatusBadge status={r.status} /></td><td>{r.createdBy ?? '–'}</td><td>{showTime(r.finishedAt)}</td></tr>))}</Table>}</Loaded></Card>
      <Card title="Steps"><pre className="overflow-x-auto text-xs text-on-surface-variant">{JSON.stringify(w.steps, null, 2)}</pre></Card>
      {editing && <WorkflowEditor workflow={w} onClose={() => setEditing(false)} />}
    </Page>
  )
}
