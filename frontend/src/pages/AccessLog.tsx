import { useInfiniteQuery, useMutation, useQuery } from '@tanstack/react-query'
import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { showNumber, showTime } from '@/lib/format'
import { api } from '@/lib/http'
import type { Emergency } from '@/lib/types'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loaded, Loading, Page, Select, Table } from '@/ui'

interface Entry {
  seq: number; at: string; actor: string; channel: string; operation: string; objectTypes: string[]; objectIds: string[] | null; classes: string[]; resultCount: number; detail: string | null; purpose: string | null
}
interface Verification { intact: boolean; entries: number; seq: number | null; problem: string | null }
const PAGE = 100, CHANNELS = { UI: 'application', API_KEY: 'API key', AGENT: 'agent', EXPORT: 'export', SYSTEM: 'platform' } as Record<string, string>

/** Who saw data about people. */
export default function AccessLog() {
  const [address, setAddress] = useSearchParams()
  const objectId = address.get('objectId') ?? ''
  const [filter, setFilter] = useState({ actor: '', channel: '' })
  const [related, setRelated] = useState(true)
  const query = { ...filter, objectId, related: objectId && related ? true : undefined, limit: PAGE }
  const entries = useInfiniteQuery({
    queryKey: ['access-log', query], initialPageParam: undefined as number | undefined,
    queryFn: ({ pageParam }) => api<Entry[]>('/api/v1/access-log', { query: { ...query, before: pageParam } }),
    getNextPageParam: last => last.length < PAGE ? undefined : last[last.length - 1].seq,
  })
  const emergencies = useQuery({ queryKey: ['access-log', 'emergencies'], queryFn: () => api<Emergency[]>('/api/v1/access-log/emergencies') })
  const verify = useMutation({ mutationFn: () => api<Verification>('/api/v1/access-log/verification') })
  const list = entries.data?.pages.flat() ?? []
  return (
    <Page title="Access log" description="Who saw or changed data about people. Entries cannot be changed; the check finds out whether somebody did it in the database."
      actions={<Button disabled={verify.isPending} onClick={() => verify.mutate()}>Check the entries</Button>}>
      <ErrorBox error={entries.error ?? verify.error} />
      {verify.data && <p role="status" className={`text-sm ${verify.data.intact ? 'text-success' : 'text-error'}`}>{verify.data.intact ? `All ${showNumber(verify.data.entries)} entries are as they were written.` : `Entry ${verify.data.seq}: ${verify.data.problem}`}</p>}
      <form className="flex flex-wrap items-end gap-2" onSubmit={e => { e.preventDefault(); const f = new FormData(e.currentTarget); setFilter({ actor: String(f.get('actor')).trim(), channel: String(f.get('channel')) }) }}>
        <Field label="Person"><Input name="actor" placeholder="E-mail address" className="w-64" /></Field>
        <Field label="Way"><Select name="channel" className="w-40"><option value="">all</option>{Object.entries(CHANNELS).map(([id, name]) => <option key={id} value={id}>{name}</option>)}</Select></Field>
        <Button type="submit">Filter</Button>
      </form>
      {objectId && <div className="flex flex-wrap items-center gap-4 text-sm"><span>Only about <Link className="text-blue-300 hover:underline" to={`/objects/${objectId}`}>one object</Link></span>
        <label className="flex items-center gap-2"><input type="checkbox" checked={related} onChange={e => setRelated(e.target.checked)} />and what is linked to it</label><Button kind="ghost" onClick={() => setAddress({})}>Show all</Button></div>}
      <Card padded={false}>{entries.isPending ? <Loading /> : list.length === 0 ? <Empty>No entries.</Empty> : <Table head={['When', 'Who', 'Way', 'What', 'Objects', 'Purpose']}>{list.map(e => (
        <tr key={e.seq}><td className="whitespace-nowrap">{showTime(e.at)}</td><td>{e.actor}</td><td className="whitespace-nowrap">{CHANNELS[e.channel] ?? e.channel.toLowerCase()}</td>
          <td>{e.operation} {e.objectTypes.join(', ')}{e.detail && <p className="text-xs text-on-surface-dim">{e.detail}</p>}</td>
          <td>{e.objectIds?.length === 1 ? <Link className="text-blue-300 hover:underline" to={`/objects/${e.objectIds[0]}`}>open</Link> : showNumber(e.resultCount)}</td><td className="max-w-xs text-xs">{e.purpose ?? '–'}</td></tr>))}</Table>}</Card>
      {entries.hasNextPage && <Button disabled={entries.isFetchingNextPage} onClick={() => entries.fetchNextPage()}>Earlier entries</Button>}
      <Card title="Emergency access" padded={false}><Loaded query={emergencies}>{all => all.length === 0 ? <Empty>Nobody lifted the restrictions of a data profile.</Empty> : <Table head={['Who', 'Reason', 'From', 'Until', '']}>{all.map(e => (
        <tr key={e.id}><td>{e.user}</td><td>{e.reason}</td><td className="whitespace-nowrap">{showTime(e.startedAt)}</td><td className="whitespace-nowrap">{showTime(e.endsAt)}</td><td>{new Date(e.endsAt) > new Date() && <Badge tone="warn">now</Badge>}</td></tr>))}</Table>}</Loaded></Card>
    </Page>
  )
}
