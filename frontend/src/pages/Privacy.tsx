import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, Select, Table, Textarea } from '@/ui'

interface Request { identifiers: string[]; mode: string; reason: string | null }
interface Key { version: number; status: 'ACTIVE' | 'RETIRING' | 'RETIRED'; createdAt: string; sweptAt: string | null }
interface Report { executed: boolean; objects: { id: string; objectType: string; properties: string[] }[]; records: Record<string, number> }

export default function Privacy() {
  return <Page title="Privacy" description="Erase a person, and manage the keys that protect the data about people."><Erase /><Keys /></Page>
}

/** Values that name people are encrypted with a key of the workspace. */
function Keys() {
  const queries = useQueryClient()
  const keys = useQuery({ queryKey: ['privacy', 'keys'], queryFn: () => api<Key[]>('/api/v1/privacy/keys'), refetchInterval: q => q.state.data?.some(k => k.status === 'RETIRING') ? 3000 : false })
  const rotate = useMutation({ mutationFn: () => api<Key[]>('/api/v1/privacy/keys', { method: 'POST' }), onSuccess: data => queries.setQueryData(['privacy', 'keys'], data) })
  const moving = keys.data?.some(k => k.status === 'RETIRING')
  return (
    <Card title="Encryption keys" padded={false} actions={<Button disabled={rotate.isPending || moving || !keys.data?.length} onClick={() => { if (confirm('Create a new key? The data is encrypted again in the background and stays usable.')) rotate.mutate() }}>New key</Button>}>
      <ErrorBox error={rotate.error} />
      <Loaded query={keys}>{list => list.length === 0 ? <Empty>There is no key yet. The first value that needs protection creates one.</Empty> : <Table head={['Key', 'State', 'Created', 'All data checked']}>{list.map(k => (
        <tr key={k.version}><td>{k.version}</td><td><Badge tone={k.status === 'ACTIVE' ? 'good' : k.status === 'RETIRING' ? 'warn' : 'neutral'}>{{ ACTIVE: 'in use', RETIRING: 'data is being moved', RETIRED: 'replaced' }[k.status]}</Badge></td>
          <td>{showTime(k.createdAt)}</td><td>{k.sweptAt ? showTime(k.sweptAt) : '–'}</td></tr>))}</Table>}</Loaded>
    </Card>
  )
}

/** Erases what is stored about a person, after a look at what that is. */
function Erase() {
  const queries = useQueryClient()
  const [request, setRequest] = useState<Request | null>(null)
  const preview = useMutation({ mutationFn: (body: Request) => api<Report>('/api/v1/privacy/erasure/preview', { body }), onSuccess: (_, body) => setRequest(body) })
  const erase = useMutation({ mutationFn: (body: Request) => api<Report>('/api/v1/privacy/erasure', { body }), onSuccess: () => { setRequest(null); preview.reset(); queries.invalidateQueries() } })
  const report = erase.data ?? preview.data
  return (
    <>
      <Card title="Erase a person">
        <p className="mb-4 text-sm text-on-surface-dim">Removes the values that name a person from objects, their history, comments and logs. This cannot be undone.</p>
        <form className="space-y-4" onSubmit={e => {
          e.preventDefault()
          const f = new FormData(e.currentTarget)
          erase.reset()
          preview.mutate({ identifiers: String(f.get('identifiers')).split('\n').map(i => i.trim()).filter(Boolean), mode: String(f.get('mode')), reason: String(f.get('reason')) || null })
        }}>
          <Field label="What identifies the person, one per line" hint="Such as the e-mail address, the full name and the telephone number; at least 5 characters each"><Textarea name="identifiers" required onChange={() => setRequest(null)} /></Field>
          <div className="flex flex-wrap gap-3">
            <Field label="Search"><Select name="mode" className="w-72" onChange={() => setRequest(null)}><option value="EXACT">values that are the same</option><option value="PARTIAL">values that contain it, which can hit others</option></Select></Field>
            <Field label="Reason (optional)"><Input name="reason" maxLength={500} className="w-72" /></Field></div>
          <Button type="submit" disabled={preview.isPending}>Show what would be erased</Button>
        </form>
      </Card>
      <ErrorBox error={preview.error ?? erase.error} />
      {report && <Card title={report.executed ? 'Erased' : `${report.objects.length} objects would change`} padded={false} actions={request && <Button kind="danger" disabled={erase.isPending} onClick={() => { if (confirm('Erase this data for good?')) erase.mutate(request) }}>Erase for good</Button>}>
        {report.objects.length === 0 ? <Empty>No object contains it.{!report.executed && ' Comments and logs are searched when erasing.'}</Empty> : <Table head={['Kind', 'Object', 'Values']}>{report.objects.map(o => (
          <tr key={o.id}><td>{o.objectType}</td><td><Link className="text-blue-300 hover:underline" to={`/objects/${o.id}`}>open</Link></td><td>{o.properties.join(', ')}</td></tr>))}</Table>}
        {report.executed && Object.keys(report.records).length > 0 && <p className="px-5 py-4 text-sm text-on-surface-dim">Also changed: {Object.entries(report.records).map(([kind, n]) => `${kind} (${n})`).join(', ')}</p>}
      </Card>}
    </>
  )
}
