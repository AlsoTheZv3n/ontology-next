import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { useSession } from '@/lib/session'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, Table } from '@/ui'
import { ProfileSelect } from '@/ui/ProfileSelect'

interface ApiKey { id: string; name: string; hint: string; scopes: string[]; active: boolean; createdBy: string; createdAt: string; expiresAt: string | null; lastUsedAt: string | null }

export default function ApiKeys() {
  const queries = useQueryClient()
  const { user } = useSession()
  const [secret, setSecret] = useState<string | null>(null)
  const keys = useQuery({ queryKey: ['api-keys'], queryFn: () => api<ApiKey[]>('/api/v1/api-keys') })
  const refresh = () => queries.invalidateQueries({ queryKey: ['api-keys'] })
  const create = useMutation({
    mutationFn: (f: FormData) => api<{ key: ApiKey; secret: string }>('/api/v1/api-keys', { body: { name: f.get('name'), scopes: f.getAll('scope'), expiresAt: f.get('expires') ? new Date(String(f.get('expires'))).toISOString() : null } }),
    onSuccess: k => { setSecret(k.secret); refresh() },
  })
  const revoke = useMutation({ mutationFn: (id: string) => api(`/api/v1/api-keys/${id}`, { method: 'DELETE' }), onSettled: refresh })
  return (
    <Page title="API keys" description="For programs that work with this workspace. A key can do what it is allowed here, and nothing else.">
      <ErrorBox error={create.error ?? revoke.error} />
      {secret && <Card title="The new key"><p className="text-sm">Copy it now. It is not shown again.</p><p className="my-3 break-all rounded bg-surface-dim p-3 font-mono text-xs">{secret}</p>
        <div className="flex gap-2"><Button kind="primary" onClick={() => navigator.clipboard.writeText(secret)}>Copy</Button><Button onClick={() => setSecret(null)}>Done</Button></div></Card>}
      <Card title="New key">
        <form className="space-y-4" onSubmit={e => { e.preventDefault(); create.mutate(new FormData(e.currentTarget)) }}>
          <div className="flex flex-wrap gap-3"><Field label="Name"><Input name="name" required maxLength={255} className="w-72" /></Field><Field label="Valid until (optional)"><Input name="expires" type="date" className="w-44" /></Field></div>
          <fieldset><legend className="mb-2 text-xs font-medium text-on-surface-variant">Allowed to</legend>
            <div className="grid gap-1.5 sm:grid-cols-3 lg:grid-cols-4">{user.permissions.filter(p => !['users:manage', 'api-keys:manage', 'tenant:manage', 'privacy:manage', 'access-log:read'].includes(p)).map(p => (
              <label key={p} className="flex items-center gap-2 text-sm"><input type="checkbox" name="scope" value={p} defaultChecked={p === 'schema:read' || p === 'objects:read'} />{p}</label>))}</div></fieldset>
          <Button type="submit" kind="primary" disabled={create.isPending}>Create key</Button>
        </form>
      </Card>
      <Card title="Keys" padded={false}><Loaded query={keys}>{list => list.length === 0 ? <Empty>There are no keys.</Empty> : <Table head={['Name', 'Key', 'Allowed to', 'Sees', 'Last used', 'Valid until', '']}>{list.map(k => (
        <tr key={k.id}><td>{k.name}<p className="text-xs text-on-surface-dim">{k.createdBy}</p></td><td className="whitespace-nowrap font-mono text-xs">{k.hint}</td><td className="max-w-md text-xs">{k.scopes.join(', ')}</td><td>{k.active && <ProfileSelect of="api-keys" id={k.id} name={k.name} />}</td>
          <td className="whitespace-nowrap">{showTime(k.lastUsedAt)}</td><td className="whitespace-nowrap">{k.expiresAt ? showTime(k.expiresAt) : 'no end'}</td>
          <td className="text-right">{k.active ? <Button kind="danger" disabled={revoke.isPending} onClick={() => { if (confirm(`Revoke ${k.name}? Programs that use it stop working.`)) revoke.mutate(k.id) }}>Revoke</Button> : <Badge tone="bad">revoked</Badge>}</td></tr>))}</Table>}</Loaded></Card>
    </Page>
  )
}
