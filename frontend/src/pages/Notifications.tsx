import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { pageOf, showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { Badge, Button, Card, Empty, Loaded, Page } from '@/ui'

interface Notification { id: string; type: string; title: string; message: string | null; link: string | null; read: boolean; createdAt: string }

export default function Notifications() {
  const queries = useQueryClient()
  const list = useQuery({ queryKey: ['notifications', 'all'], queryFn: () => api<Notification[]>('/api/v1/notifications', { query: { limit: 100 } }) })
  const refresh = { onSuccess: () => queries.invalidateQueries({ queryKey: ['notifications'] }) }
  const read = useMutation({ mutationFn: (id: string) => api(`/api/v1/notifications/${id}/read`, { method: 'POST' }), ...refresh })
  const readAll = useMutation({ mutationFn: () => api('/api/v1/notifications/read-all', { method: 'POST' }), ...refresh })
  return (
    <Page title="Notifications" actions={<Button disabled={readAll.isPending} onClick={() => readAll.mutate()}>Mark all as read</Button>}>
      <Card padded={false}><Loaded query={list}>{all => all.length === 0 ? <Empty>There are no notifications.</Empty> : <ul className="divide-y divide-outline-variant/15">{all.map(n => {
        const page = pageOf(n.link)
        return (
          <li key={n.id} className="flex items-start gap-4 px-5 py-3.5">
            <div className="min-w-0 flex-1">
              <p className="text-sm font-medium">{page ? <Link className="text-blue-300 hover:underline" to={page} onClick={() => { if (!n.read) read.mutate(n.id) }}>{n.title}</Link> : n.title} {!n.read && <Badge tone="info">new</Badge>}</p>
              {n.message && <p className="mt-0.5 whitespace-pre-wrap text-sm text-on-surface-dim">{n.message}</p>}
              <p className="mt-0.5 text-xs text-on-surface-dim">{showTime(n.createdAt)}</p>
            </div>
            {!n.read && <Button onClick={() => read.mutate(n.id)}>Read</Button>}
          </li>)
      })}</ul>}</Loaded></Card>
    </Page>
  )
}
