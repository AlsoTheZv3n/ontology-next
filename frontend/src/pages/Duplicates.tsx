import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { label, showValue } from '@/lib/format'
import { api } from '@/lib/http'
import { useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { DuplicatePair, StoredObject } from '@/lib/types'
import { Badge, Button, Card, Empty, ErrorBox, Loaded, Page, Select, Table } from '@/ui'

const nameOf = (o: StoredObject) => label({ objectType: o.objectTypeName, properties: o.properties })

export default function Duplicates() {
  const queries = useQueryClient()
  const { can } = useSession()
  const manage = can('quality:manage')
  const types = useObjectTypes()
  const [last, setLast] = useState<{ id: string; text: string } | null>(null)
  const pairs = useQuery({ queryKey: ['duplicates'], queryFn: () => api<DuplicatePair[]>('/api/v1/resolution/pending') })
  const refresh = () => queries.invalidateQueries({ queryKey: ['duplicates'] })
  const merge = useMutation({ mutationFn: ({ pair, winner }: { pair: DuplicatePair; winner: string }) => api(`/api/v1/resolution/${pair.id}/approve`, { method: 'POST', query: { winner } }), onSuccess: (_, { pair }) => { setLast({ id: pair.id, text: `${nameOf(pair.a)} and ${nameOf(pair.b)} are one object now.` }); refresh() } })
  const reject = useMutation({ mutationFn: (pair: DuplicatePair) => api(`/api/v1/resolution/${pair.id}/reject`, { method: 'POST' }), onSuccess: (_, pair) => { setLast({ id: pair.id, text: `${nameOf(pair.a)} and ${nameOf(pair.b)} stay separate.` }); refresh() } })
  const undo = useMutation({ mutationFn: (id: string) => api(`/api/v1/resolution/${id}/undo`, { method: 'POST' }), onSuccess: () => { setLast(null); refresh() } })
  const scan = useMutation({ mutationFn: (objectType: string) => api<{ objects: number }>('/api/v1/resolution/scan', { method: 'POST', query: { objectType } }) })
  return (
    <Page title="Duplicates" description="Objects that may be the same. The one you keep gets the links and the missing values of the other." actions={manage && <form className="flex gap-2" onSubmit={e => { e.preventDefault(); scan.mutate(String(new FormData(e.currentTarget).get('type'))) }}>
      <Select name="type" aria-label="Object type" className="w-48">{types.data?.map(t => <option key={t.id} value={t.apiName}>{t.displayName}</option>)}</Select><Button type="submit" disabled={scan.isPending}>Look for duplicates</Button></form>}>
      <ErrorBox error={merge.error ?? reject.error ?? undo.error ?? scan.error} />
      {scan.data && <p role="status" className="text-sm text-on-surface-dim">{scan.data.objects} objects are being checked. Reload the page in a moment.</p>}
      {last && <p role="status" className="flex items-center gap-3 rounded-lg bg-surface-high px-4 py-2.5 text-sm">{last.text}<Button kind="ghost" disabled={undo.isPending} onClick={() => undo.mutate(last.id)}>Undo</Button></p>}
      <Loaded query={pairs}>{list => list.length === 0 ? <Card><Empty>No pair waits for a decision.</Empty></Card> : list.map(p => (
        <Card key={p.id} title={<>{p.a.objectTypeName} <Badge tone="info">{Math.round(p.confidence * 100)} % alike</Badge></>} padded={false} actions={manage && <Button disabled={reject.isPending} onClick={() => reject.mutate(p)}>Keep both</Button>}>
          <Table head={['', <Side key="a" o={p.a} onKeep={manage ? () => merge.mutate({ pair: p, winner: p.a.id }) : undefined} />, <Side key="b" o={p.b} onKeep={manage ? () => merge.mutate({ pair: p, winner: p.b.id }) : undefined} />]}>
            {[...new Set([...Object.keys(p.a.properties), ...Object.keys(p.b.properties)])].map(k => {
              const same = JSON.stringify(p.a.properties[k]) === JSON.stringify(p.b.properties[k])
              return <tr key={k}><td className="text-on-surface-dim">{k}</td>{[p.a, p.b].map(o => <td key={o.id} className={same ? 'text-on-surface-dim' : 'font-medium'}>{showValue(o.properties[k])}</td>)}</tr>
            })}</Table>
        </Card>))}</Loaded>
    </Page>
  )
}

const Side = ({ o, onKeep }: { o: StoredObject; onKeep?: () => void }) => (
  <span className="flex items-center gap-3"><Link className="text-sm text-blue-300 hover:underline" to={`/objects/${o.id}`}>{nameOf(o)}</Link>{onKeep && <Button className="h-7" onClick={onKeep}>Keep this one</Button>}</span>)
