import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { showNumber, showTime, showValue } from '@/lib/format'
import { api } from '@/lib/http'
import { useSession } from '@/lib/session'
import type { Json } from '@/lib/types'
import { Button, Card, Empty, ErrorBox, Loaded, Page, Table } from '@/ui'

interface Failed { id: string; error: string | null; createdAt: string; what: string; content: Json }
interface DeadJob { id: string; type: string; payload: Json; attempts: number; lastError: string | null; createdAt: string }
interface DeadEvent { id: string; event: Json; error: string | null; createdAt: string }

/** Background work that gave up, and what was used this month. */
export default function Operations() {
  const { can } = useSession()
  const usage = useQuery({ queryKey: ['usage'], enabled: can('reports:read'), queryFn: () => api<{ events: Record<string, number> }>('/api/v1/billing/usage') })
  return (
    <Page title="Operations" description="Work in the background that did not succeed, and the usage of this month.">
      {can('workflows:manage') && <FailedList title="Failed jobs" path="/api/v1/jobs" again="retry" read={() => api<DeadJob[]>('/api/v1/jobs/dead').then(l => l.map(j => ({ id: j.id, error: j.lastError, createdAt: j.createdAt, what: `${j.type}, ${j.attempts} attempts`, content: j.payload })))} />}
      {can('connectors:manage') && <FailedList title="Changes of databases that could not be applied" path="/api/v1/cdc/dlq" again="replay" read={() => api<DeadEvent[]>('/api/v1/cdc/dlq').then(l => l.map(e => ({ id: e.id, error: e.error, createdAt: e.createdAt, what: 'change', content: e.event })))} />}
      {can('reports:read') && <Card title="Usage this month" padded={false}><Loaded query={usage}>{u => Object.keys(u.events).length === 0 ? <Empty>Nothing was counted this month.</Empty>
        : <Table head={['Kind', 'Number']}>{Object.entries(u.events).map(([kind, n]) => <tr key={kind}><td>{kind.replaceAll('_', ' ').toLowerCase()}</td><td className="tabular-nums">{showNumber(n)}</td></tr>)}</Table>}</Loaded></Card>}
    </Page>
  )
}

function FailedList({ title, path, again, read }: { title: string; path: string; again: string; read: () => Promise<Failed[]> }) {
  const queries = useQueryClient()
  const list = useQuery({ queryKey: ['failed', path], queryFn: read })
  const act = useMutation({ mutationFn: ({ id, discard }: { id: string; discard: boolean }) => api(discard ? `${path}/${id}` : `${path}/${id}/${again}`, { method: discard ? 'DELETE' : 'POST' }), onSettled: () => queries.invalidateQueries({ queryKey: ['failed', path] }) })
  return (
    <Card title={title} padded={false}>
      {act.error && <div className="p-5"><ErrorBox error={act.error} /></div>}
      <Loaded query={list}>{all => all.length === 0 ? <Empty>Nothing failed.</Empty> : <Table head={['When', 'What', 'Reason', 'Content', '']}>{all.map(f => (
        <tr key={f.id}><td className="whitespace-nowrap">{showTime(f.createdAt)}</td><td>{f.what}</td><td className="max-w-sm break-words text-error">{f.error}</td><td className="max-w-xs truncate font-mono text-xs text-on-surface-dim">{showValue(f.content)}</td>
          <td className="whitespace-nowrap text-right"><Button kind="ghost" disabled={act.isPending} onClick={() => act.mutate({ id: f.id, discard: false })}>Try again</Button><Button kind="ghost" disabled={act.isPending} onClick={() => act.mutate({ id: f.id, discard: true })}>Give up</Button></td></tr>))}</Table>}</Loaded>
    </Card>
  )
}
