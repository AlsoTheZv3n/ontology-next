import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { showNumber, showTime } from '@/lib/format'
import { api, gql } from '@/lib/http'
import { useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { ActionEntry, ObjectType, SourceInfo } from '@/lib/types'
import { Badge, Card, Empty, Loaded, Page, Table } from '@/ui'

/** One request for the number of objects of every type. */
async function countAll(types: ObjectType[]): Promise<Record<string, number>> {
  if (types.length === 0) return {}
  const fields = types.map((t, i) => `t${i}: searchObjects(objectType: ${JSON.stringify(t.apiName)}, pagination: {limit: 1}) { totalCount }`)
  const data = await gql<Record<string, { totalCount: number }>>(`{ ${fields.join(' ')} }`)
  return Object.fromEntries(types.map((t, i) => [t.apiName, data[`t${i}`].totalCount]))
}

export default function Overview() {
  const { user, can } = useSession()
  const types = useObjectTypes()
  const counts = useQuery({ queryKey: ['counts', types.data?.map(t => t.apiName)], queryFn: () => countAll(types.data!), enabled: !!types.data && can('objects:read') })
  const sources = useQuery({ queryKey: ['sources'], queryFn: () => api<SourceInfo[]>('/api/v1/sources'), enabled: can('objects:read') })
  const pending = useQuery({
    queryKey: ['actions', 'pending'], enabled: can('actions:read'),
    queryFn: async () => (await gql<{ getPendingActions: ActionEntry[] }>('{ getPendingActions(limit: 5) { id actionType objectId status performedBy performedAt reasoning } }')).getPendingActions,
  })
  return (
    <Page title="Overview" description={`Signed in as ${user.email}`}>
      <Card title="Objects" padded={false}>
        <Loaded query={types}>{list => list.length === 0
          ? <Empty>There are no object types yet. {can('schema:write') && <Link className="text-blue-300 hover:underline" to="/schema">Start with a template or define your own</Link>}</Empty>
          : <Table head={['Type', 'Description', 'Objects']}>{list.map(t => (
            <tr key={t.id}>
              <td><Link className="font-medium text-blue-300 hover:underline" to={`/browse/${t.apiName}`}>{t.displayName}</Link></td>
              <td className="text-on-surface-dim">{t.description}</td>
              <td className="tabular-nums">{counts.data ? showNumber(counts.data[t.apiName] ?? 0) : '…'}</td>
            </tr>))}</Table>}</Loaded>
      </Card>
      <div className="grid gap-5 lg:grid-cols-2">
        {can('actions:read') && <Card title="Waiting for approval" padded={false}>
          <Loaded query={pending}>{list => list.length === 0 ? <Empty>Nothing is waiting.</Empty> : <Table head={['Action', 'Requested by', 'When']}>{list.map(a => (
            <tr key={a.id}><td><Link className="text-blue-300 hover:underline" to="/actions">{a.actionType}</Link></td><td>{a.performedBy}</td><td className="whitespace-nowrap">{showTime(a.performedAt)}</td></tr>))}</Table>}</Loaded>
        </Card>}
        {can('objects:read') && <Card title="Data sources" padded={false}>
          <Loaded query={sources}>{list => list.length === 0 ? <Empty>No data source is connected.</Empty> : <Table head={['Source', 'Last delivery', '']}>{list.map(s => (
            <tr key={s.name}><td>{s.displayName}</td><td className="whitespace-nowrap">{showTime(s.lastDeliveryAt)}</td><td>{s.overdue ? <Badge tone="warn">overdue</Badge> : <Badge tone="good">on time</Badge>}</td></tr>))}</Table>}</Loaded>
        </Card>}
      </div>
    </Page>
  )
}
