import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { showNumber, showTime } from '@/lib/format'
import { api, download } from '@/lib/http'
import { useSession } from '@/lib/session'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, Select, StatusBadge, Table } from '@/ui'

interface Workspace { tenant: { name: string; slug: string; plan: string; maxObjectTypes: number; maxObjects: number; maxConnectors: number }; usage: { objectTypes: number; objects: number; connectors: number; users: number } }
interface Transfer { id: string; kind: string; status: string; fileId: string | null; fileSize: number | null; error: string | null; createdBy: string; createdAt: string }
interface Preferences { language: string; channels: { channel: string; events: string[]; digest: boolean; config: Record<string, unknown> }[]; available: string[] }

export default function Settings() {
  const { can } = useSession()
  return (
    <Page title="Settings">
      {can('schema:read') && <WorkspaceCard />}
      <Password />
      <Mail />
      {can('schema:read') && <Medical />}
      {can('schema:read') && <LanguageModels />}
      {can('export:run') && <Transfers />}
    </Page>
  )
}

function WorkspaceCard() {
  const workspace = useQuery({ queryKey: ['tenant'], queryFn: () => api<Workspace>('/api/v1/tenant') })
  return <Card title="Workspace" padded={false}><Loaded query={workspace}>{({ tenant, usage }) => <Table head={['', 'In use', 'Limit']}>
    <tr><td>Plan</td><td>{tenant.plan.toLowerCase()}</td><td>–</td></tr>
    {([['Object types', usage.objectTypes, tenant.maxObjectTypes], ['Objects', usage.objects, tenant.maxObjects], ['Data sources', usage.connectors, tenant.maxConnectors], ['Members', usage.users, null]] as const).map(([name, used, limit]) =>
      <tr key={name}><td>{name}</td><td className="tabular-nums">{showNumber(used)}</td><td className="tabular-nums">{limit === null ? '–' : limit < 0 ? 'none' : showNumber(limit)}</td></tr>)}
  </Table>}</Loaded></Card>
}

function Password() {
  const save = useMutation({
    mutationFn: async (f: FormData) => {
      if (f.get('newPassword') !== f.get('repeated')) throw new Error('The two new passwords are different')
      await api('/api/v1/me/password', { body: { currentPassword: f.get('currentPassword'), newPassword: f.get('newPassword') } })
    },
  })
  return (
    <Card title="Password">
      <form className="flex flex-wrap items-end gap-3" onSubmit={e => { e.preventDefault(); save.mutate(new FormData(e.currentTarget)) }}>
        <Field label="Current one"><Input name="currentPassword" type="password" required autoComplete="current-password" className="w-56" /></Field>
        <Field label="New one"><Input name="newPassword" type="password" required minLength={12} autoComplete="new-password" className="w-56" /></Field>
        <Field label="Repeat it"><Input name="repeated" type="password" required autoComplete="new-password" className="w-56" /></Field>
        <Button type="submit" disabled={save.isPending}>Change</Button>
      </form>
      <div className="mt-3"><ErrorBox error={save.error} />{save.isSuccess && <p role="status" className="text-sm text-success">The password was changed.</p>}</div>
    </Card>
  )
}

function Mail() {
  const queries = useQueryClient()
  const settings = useQuery({ queryKey: ['notifications', 'settings'], queryFn: () => api<Preferences>('/api/v1/notifications/settings') })
  const save = useMutation({
    mutationFn: (f: FormData) => {
      const others = settings.data!.channels.filter(c => c.channel !== 'EMAIL')
      const before = settings.data!.channels.find(c => c.channel === 'EMAIL')
      const mail = f.get('mail') === 'off' ? [] : [{ channel: 'EMAIL', events: before?.events ?? [], digest: f.get('mail') === 'digest', config: before?.config ?? {} }]
      return api<Preferences>('/api/v1/notifications/settings', { method: 'PUT', body: { language: f.get('language'), channels: [...others, ...mail] } })
    },
    onSuccess: () => queries.invalidateQueries({ queryKey: ['notifications', 'settings'] }),
  })
  return (
    <Card title="Notifications">
      <Loaded query={settings}>{s => {
        const mail = s.channels.find(c => c.channel === 'EMAIL')
        return (
          <form className="flex flex-wrap items-end gap-3" onSubmit={e => { e.preventDefault(); save.mutate(new FormData(e.currentTarget)) }}>
            <Field label="Language"><Select name="language" defaultValue={s.language} className="w-40"><option value="en">English</option><option value="de">Deutsch</option></Select></Field>
            <Field label="By e-mail"><Select name="mail" defaultValue={!mail ? 'off' : mail.digest ? 'digest' : 'now'} disabled={!s.available.includes('EMAIL')} className="w-56"><option value="off">never</option><option value="now">at once</option><option value="digest">once a day</option></Select></Field>
            <Button type="submit" disabled={save.isPending}>Save</Button>
            {!s.available.includes('EMAIL') && <p className="text-xs text-on-surface-dim">The operator has set up no mail server.</p>}
          </form>)
      }}</Loaded>
      <div className="mt-3"><ErrorBox error={save.error} />{save.isSuccess && <p role="status" className="text-sm text-success">Saved.</p>}</div>
    </Card>
  )
}

function Medical() {
  const queries = useQueryClient()
  const { can } = useSession()
  const policy = useQuery({ queryKey: ['medical'], queryFn: () => api<{ policy: 'BLOCKED' | 'SYNTHETIC' | 'REAL' }>('/api/v1/settings/medical-data') })
  const declare = useMutation({ mutationFn: (syntheticOnly: boolean) => api('/api/v1/settings/medical-data', { method: 'PUT', body: { syntheticOnly } }), onSuccess: () => queries.invalidateQueries({ queryKey: ['medical'] }) })
  return (
    <Card title="Medical data">
      <Loaded query={policy}>{({ policy: p }) => <>
        <p className="text-sm">{p === 'BLOCKED' ? <><Badge>blocked</Badge> This workspace accepts no clinical data.</> : p === 'SYNTHETIC' ? <><Badge tone="info">invented data only</Badge> Clinical data is accepted from sources that deliver invented data.</> : <><Badge tone="warn">real data</Badge> The operator released this workspace for data of real people.</>}</p>
        {can('tenant:manage') && p !== 'REAL' && <Button className="mt-4" disabled={declare.isPending} onClick={() => { if (p === 'SYNTHETIC' || confirm('No data of real people may be entered in this workspace. Do you confirm that?')) declare.mutate(p === 'BLOCKED') }}>{p === 'BLOCKED' ? 'Allow invented data' : 'Block again'}</Button>}
      </>}</Loaded>
      <div className="mt-3"><ErrorBox error={declare.error} /></div>
    </Card>
  )
}

interface Model { provider: string; model: string; local: boolean }

/** Which language models may receive data of the workspace. */
function LanguageModels() {
  const queries = useQueryClient()
  const { can } = useSession()
  const setting = useQuery({ queryKey: ['language-models'], queryFn: () => api<{ allowed: string[] | null; inUse: Model | null; configured: Model[]; namesHidden: boolean }>('/api/v1/settings/language-models') })
  const allow = useMutation({ mutationFn: (allowed: string[] | null) => api('/api/v1/settings/language-models', { method: 'PUT', body: { allowed } }), onSuccess: () => queries.invalidateQueries({ queryKey: ['language-models'] }) })
  return (
    <Card title="Language model">
      <Loaded query={setting}>{({ allowed, inUse, configured, namesHidden }) => <>
        <p className="text-sm">{inUse ? <><Badge tone={inUse.local ? 'good' : 'info'}>{inUse.local ? 'on this installation' : 'external'}</Badge> The agent uses {inUse.model} ({inUse.provider}).{namesHidden && ' It receives placeholders in place of names and other values that identify people.'}</>
          : <><Badge>none</Badge> {configured.length > 0 ? 'The model of this installation is not allowed here, so the agent does not work.' : 'The operator has set up no language model.'}</>}</p>
        {can('tenant:manage') && <div className="mt-4 max-w-md"><Field label="Data of this workspace may go to"><Select value={allowed === null ? '' : allowed.join()} disabled={allow.isPending} onChange={e => allow.mutate(e.target.value ? e.target.value.split(',') : null)}>
          <option value="">every model that the operator sets up</option><option value="local">models on this installation only</option>
          {allowed !== null && allowed.join() !== 'local' && <option value={allowed.join()}>{allowed.join(', ')}</option>}
          {configured.filter(m => !m.local && allowed?.join() !== m.provider).map(m => <option key={m.provider} value={m.provider}>{m.provider} only</option>)}</Select></Field></div>}
      </>}</Loaded>
      <div className="mt-3"><ErrorBox error={allow.error} /></div>
    </Card>
  )
}

function Transfers() {
  const queries = useQueryClient()
  const list = useQuery({ queryKey: ['transfers'], queryFn: () => api<Transfer[]>('/api/v1/data/transfers'), refetchInterval: q => q.state.data?.some(t => t.status === 'PENDING' || t.status === 'RUNNING') ? 2000 : false })
  const start = useMutation({ mutationFn: () => api('/api/v1/data/exports', { method: 'POST' }), onSuccess: () => queries.invalidateQueries({ queryKey: ['transfers'] }) })
  const save = useMutation({ mutationFn: async (t: Transfer) => { const link = await api<{ url: string }>(`/api/v1/data/transfers/${t.id}/download-link`, { method: 'POST' }); await download(new URL(link.url, location.origin).pathname + new URL(link.url, location.origin).search, `export-${t.createdAt.slice(0, 10)}.zip`) } })
  return (
    <Card title="Export" padded={false} actions={<Button disabled={start.isPending} onClick={() => start.mutate()}>Export everything</Button>}>
      {(start.error || save.error) && <div className="p-5"><ErrorBox error={start.error ?? save.error} /></div>}
      <Loaded query={list}>{all => all.length === 0 ? <Empty>Nothing was exported yet.</Empty> : <Table head={['When', 'What', 'By', 'State', '']}>{all.map(t => (
        <tr key={t.id}><td>{showTime(t.createdAt)}</td><td>{t.kind.toLowerCase()}</td><td>{t.createdBy}</td><td><StatusBadge status={t.status} />{t.error && <p className="mt-1 text-xs text-error">{t.error}</p>}</td>
          <td className="text-right">{t.kind === 'EXPORT' && t.status === 'COMPLETED' && t.fileId && <Button kind="ghost" onClick={() => save.mutate(t)}>Download{t.fileSize ? ` (${showNumber(Math.ceil(t.fileSize / 1024))} KB)` : ''}</Button>}</td></tr>))}</Table>}</Loaded>
    </Card>
  )
}
