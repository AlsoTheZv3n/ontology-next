import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { useSession } from '@/lib/session'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, Select, Table } from '@/ui'
import { ProfileSelect } from '@/ui/ProfileSelect'

interface User { id: string; email: string; role: string; active: boolean; lastLoginAt: string | null }
interface Invitation { id: string; email: string; role: string; invitedBy: string; expiresAt: string }
interface Issued { email: string; token: string; expiresAt: string }
const ROLES = ['VIEWER', 'MEMBER', 'ADMIN', 'OWNER']

export default function Members() {
  const queries = useQueryClient()
  const { user } = useSession()
  const [link, setLink] = useState<{ text: string; address: string } | null>(null)
  const users = useQuery({ queryKey: ['users'], queryFn: () => api<User[]>('/api/v1/users') })
  const invitations = useQuery({ queryKey: ['invitations'], queryFn: () => api<Invitation[]>('/api/v1/invitations') })
  const refresh = () => { queries.invalidateQueries({ queryKey: ['users'] }); queries.invalidateQueries({ queryKey: ['invitations'] }) }
  const invite = useMutation({
    mutationFn: (body: { email: string; role: string }) => api<Issued>('/api/v1/invitations', { body }),
    onSuccess: i => { setLink({ text: `Send this link to ${i.email}. It works once, until ${showTime(i.expiresAt)}.`, address: `${location.origin}/accept-invitation?token=${encodeURIComponent(i.token)}` }); refresh() },
  })
  const change = useMutation({ mutationFn: ({ id, ...body }: { id: string; role?: string; active?: boolean }) => api(`/api/v1/users/${id}`, { method: 'PATCH', body }), onSettled: refresh })
  const withdraw = useMutation({ mutationFn: (id: string) => api(`/api/v1/invitations/${id}`, { method: 'DELETE' }), onSettled: refresh })
  const reset = useMutation({
    mutationFn: (id: string) => api<Issued>(`/api/v1/users/${id}/password-reset`, { method: 'POST' }),
    onSuccess: i => setLink({ text: `Send this link to ${i.email} to choose a new password. It works once, until ${showTime(i.expiresAt)}.`, address: `${location.origin}/reset-password?token=${encodeURIComponent(i.token)}` }),
  })
  return (
    <Page title="Members" description="Who has access to this workspace and what they may do.">
      <ErrorBox error={invite.error ?? change.error ?? withdraw.error ?? reset.error} />
      <Card title="Invite someone">
        <form className="flex flex-wrap items-end gap-2" onSubmit={e => { e.preventDefault(); const f = new FormData(e.currentTarget); invite.mutate({ email: String(f.get('email')), role: String(f.get('role')) }) }}>
          <Field label="E-mail"><Input name="email" type="email" required className="w-72" /></Field>
          <Field label="Role"><Select name="role" defaultValue="MEMBER" className="w-40">{ROLES.map(r => <option key={r} value={r}>{r.toLowerCase()}</option>)}</Select></Field>
          <Button type="submit" kind="primary" disabled={invite.isPending}>Create invitation</Button>
        </form>
        {link && <div className="mt-4 rounded-lg border border-outline-variant/40 p-4 text-sm"><p>{link.text}</p><p className="mt-2 break-all rounded bg-surface-dim p-2 font-mono text-xs">{link.address}</p>
          <Button className="mt-3" onClick={() => navigator.clipboard.writeText(link.address)}>Copy</Button></div>}
      </Card>
      <Card title="Members" padded={false}><Loaded query={users}>{list => <Table head={['E-mail', 'Role', 'Sees', 'Last sign-in', '', '']}>{list.map(u => (
        <tr key={u.id}>
          <td>{u.email}{u.id === user.id && <span className="ml-2 text-xs text-on-surface-dim">you</span>}</td>
          <td><Select aria-label={`Role of ${u.email}`} className="w-32" value={u.role} disabled={change.isPending} onChange={e => change.mutate({ id: u.id, role: e.target.value })}>{ROLES.map(r => <option key={r} value={r}>{r.toLowerCase()}</option>)}</Select></td>
          <td><ProfileSelect of="users" id={u.id} name={u.email} /></td>
          <td className="whitespace-nowrap">{showTime(u.lastLoginAt)}</td><td>{!u.active && <Badge tone="bad">blocked</Badge>}</td>
          <td className="whitespace-nowrap text-right">{u.id !== user.id && <><Button kind="ghost" onClick={() => reset.mutate(u.id)}>Reset password</Button><Button kind="ghost" onClick={() => change.mutate({ id: u.id, active: !u.active })}>{u.active ? 'Block' : 'Unblock'}</Button></>}</td>
        </tr>))}</Table>}</Loaded></Card>
      <Card title="Open invitations" padded={false}><Loaded query={invitations}>{list => list.length === 0 ? <Empty>No invitation is open.</Empty> : <Table head={['E-mail', 'Role', 'Invited by', 'Valid until', '']}>{list.map(i => (
        <tr key={i.id}><td>{i.email}</td><td>{i.role.toLowerCase()}</td><td>{i.invitedBy}</td><td>{showTime(i.expiresAt)}</td><td className="text-right"><Button kind="ghost" onClick={() => withdraw.mutate(i.id)}>Withdraw</Button></td></tr>))}</Table>}</Loaded></Card>
    </Page>
  )
}
