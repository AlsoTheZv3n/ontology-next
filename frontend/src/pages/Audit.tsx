import { useInfiniteQuery, useMutation } from '@tanstack/react-query'
import { Download } from 'lucide-react'
import { useState } from 'react'
import { showTime, showValue } from '@/lib/format'
import { api, download } from '@/lib/http'
import type { Json } from '@/lib/types'
import { Button, Card, Empty, ErrorBox, Field, Input, Loading, Page, Table } from '@/ui'

interface Event { id: string; category: string; type: string; actor: string; resourceType: string | null; details: { [key: string]: Json } | null; ipAddress: string | null; createdAt: string }
const PAGE = 100

export default function Audit() {
  const [actor, setActor] = useState('')
  const events = useInfiniteQuery({
    queryKey: ['audit', actor], initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) => api<Event[]>('/api/v1/audit', { query: { actor, to: pageParam, limit: PAGE } }),
    getNextPageParam: last => last.length < PAGE ? undefined : last[last.length - 1].createdAt,
  })
  const save = useMutation({ mutationFn: () => download('/api/v1/audit/export', 'audit-events.csv') })
  const list = [...new Map((events.data?.pages.flat() ?? []).map(e => [e.id, e])).values()]
  return (
    <Page title="Audit trail" description="Who did what in this workspace. Entries cannot be changed." actions={<Button disabled={save.isPending} onClick={() => save.mutate()}><Download size={16} />CSV</Button>}>
      <ErrorBox error={events.error ?? save.error} />
      <form className="flex items-end gap-2" onSubmit={e => { e.preventDefault(); setActor(String(new FormData(e.currentTarget).get('actor')).trim()) }}>
        <Field label="Person"><Input name="actor" placeholder="E-mail address" className="w-72" /></Field><Button type="submit">Filter</Button>
      </form>
      <Card padded={false}>{events.isPending ? <Loading /> : list.length === 0 ? <Empty>No entries.</Empty> : <Table head={['When', 'What', 'Who', 'Details', 'Address']}>{list.map(e => (
        <tr key={e.id}>
          <td className="whitespace-nowrap">{showTime(e.createdAt)}</td><td className="whitespace-nowrap">{e.type.replaceAll('_', ' ').toLowerCase()}</td><td>{e.actor}</td>
          <td className="max-w-xl break-words text-xs text-on-surface-dim">{Object.entries(e.details ?? {}).map(([k, v]) => `${k}: ${showValue(v)}`).join(', ') || '–'}</td><td>{e.ipAddress ?? '–'}</td>
        </tr>))}</Table>}</Card>
      {events.hasNextPage && <Button disabled={events.isFetchingNextPage} onClick={() => events.fetchNextPage()}>Earlier entries</Button>}
    </Page>
  )
}
