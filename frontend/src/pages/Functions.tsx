import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { showNumber, showTime, showValue } from '@/lib/format'
import { api } from '@/lib/http'
import { useComputed } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { Json } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Input, Loaded, Page, Table, Textarea } from '@/ui'

interface Fn { name: string; description: string | null; parameters: string[]; expression: string; updatedBy: string; updatedAt: string }
interface Execution { formula: string; usedIn: 'PROPERTY' | 'WORKFLOW' | 'TEST'; ok: boolean; executions: number; totalMicros: number; maxMicros: number; objectId: string | null; error: string | null; executedBy: string; executedAt: string }
const USES = { PROPERTY: 'computed property', WORKFLOW: 'workflow', TEST: 'try-out' }
const showMicros = (n: number) => n < 1000 ? `${showNumber(n)} µs` : `${showNumber(Math.round(n / 100) / 10)} ms`

/** Formulas that the workspace uses in several places. */
export default function Functions() {
  const queries = useQueryClient()
  const write = useSession().can('schema:write')
  const [open, setOpen] = useState<Fn | 'new' | null>(null)
  const functions = useQuery({ queryKey: ['functions'], queryFn: () => api<Fn[]>('/api/v1/functions') })
  const computed = useComputed()
  const executions = useQuery({ queryKey: ['functions', 'executions'], queryFn: () => api<Execution[]>('/api/v1/functions/executions', { query: { limit: 50 } }) })
  const remove = useMutation({ mutationFn: (name: string) => api(`/api/v1/functions/${name}`, { method: 'DELETE' }), onSuccess: () => queries.invalidateQueries({ queryKey: ['functions'] }) })
  return (
    <Page title="Functions" description="Formulas with a name, for computed properties and workflows. They see what they are given and nothing else." actions={write && <Button kind="primary" onClick={() => setOpen('new')}>New function</Button>}>
      <ErrorBox error={remove.error} />
      <Card padded={false}><Loaded query={functions}>{list => list.length === 0 ? <Empty>There are no functions yet.</Empty> : <Table head={['Function', 'Formula', 'Changed', '']}>{list.map(f => (
        <tr key={f.name}><td><span className="font-mono text-xs">{f.name}({f.parameters.join(', ')})</span>{f.description && <p className="text-xs text-on-surface-dim">{f.description}</p>}</td><td className="max-w-lg break-words font-mono text-xs">{f.expression}</td>
          <td className="whitespace-nowrap">{showTime(f.updatedAt)}<p className="text-xs text-on-surface-dim">{f.updatedBy}</p></td>
          <td className="whitespace-nowrap text-right">{write && <><Button kind="ghost" onClick={() => setOpen(f)}>Change</Button><Button kind="ghost" onClick={() => { if (confirm(`Delete ${f.name}?`)) remove.mutate(f.name) }}>Delete</Button></>}</td></tr>))}</Table>}</Loaded></Card>
      <Card title="Computed properties" padded={false}><Loaded query={computed}>{list => list.length === 0 ? <Empty>No property is calculated. Formulas are set in the schema.</Empty> : <Table head={['Property', 'Formula']}>{list.map(c => (
        <tr key={c.propertyId}><td className="whitespace-nowrap">{c.objectType}.{c.property}</td><td className="font-mono text-xs">{c.formula}</td></tr>))}</Table>}</Loaded></Card>
      <Card title="Last executions" padded={false} actions={<Button onClick={() => executions.refetch()}>Refresh</Button>}><Loaded query={executions}>{list => list.length === 0 ? <Empty>Nothing was executed yet.</Empty> : <Table head={['When', 'Formula', 'Used in', 'Outcome', 'Duration']}>{list.map((e, i) => (
        <tr key={i}><td className="whitespace-nowrap">{showTime(e.executedAt)}</td><td>{e.formula}</td><td>{USES[e.usedIn]}</td>
          <td>{e.ok ? <Badge tone="good">{showNumber(e.executions)} worked</Badge> : <Badge tone="bad">{showNumber(e.executions)} failed</Badge>}{e.error && <p className="mt-1 text-xs text-on-surface-dim">{e.error}{e.objectId && <> · <Link className="text-blue-300 hover:underline" to={`/objects/${e.objectId}`}>object</Link></>}</p>}</td>
          <td className="whitespace-nowrap tabular-nums">{showMicros(e.totalMicros)}{e.executions > 1 && <p className="text-xs text-on-surface-dim">longest {showMicros(e.maxMicros)}</p>}</td></tr>))}</Table>}</Loaded></Card>
      {open && <Edit fn={open === 'new' ? null : open} onClose={() => setOpen(null)} />}
    </Page>
  )
}

function Edit({ fn, onClose }: { fn: Fn | null; onClose: () => void }) {
  const queries = useQueryClient()
  const [expression, setExpression] = useState(fn?.expression ?? '')
  const [parameters, setParameters] = useState(fn?.parameters.join(', ') ?? '')
  const names = parameters.split(',').map(p => p.trim()).filter(Boolean)
  const save = useMutation({
    mutationFn: (f: FormData) => api(`/api/v1/functions/${encodeURIComponent(String(f.get('name')))}`, { method: 'PUT', body: { description: f.get('description') || null, parameters: names, expression } }),
    onSuccess: () => { queries.invalidateQueries({ queryKey: ['functions'] }); onClose() },
  })
  const attempt = useMutation({
    mutationFn: (f: FormData) => api<{ value: Json; micros: number }>('/api/v1/functions/evaluate', { body: { expression, input: Object.fromEntries(names.map(n => [n, read(String(f.get(n) ?? ''))])) } }),
  })
  return (
    <Dialog title={fn ? `Change ${fn.name}` : 'New function'} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" type="submit" form="function" disabled={save.isPending}>Save</Button></>}>
      <form id="function" className="space-y-4" onSubmit={e => { e.preventDefault(); save.mutate(new FormData(e.currentTarget)) }}>
        <Field label="Name"><Input name="name" required pattern="[A-Za-z][A-Za-z0-9_]*" maxLength={50} defaultValue={fn?.name} readOnly={!!fn} className="font-mono" /></Field>
        <Field label="Parameters, with commas"><Input value={parameters} onChange={e => setParameters(e.target.value)} className="font-mono" /></Field>
        <Field label="Formula" hint="Such as round(weight / (height * height), 1)"><Textarea required rows={4} spellCheck={false} className="font-mono text-xs" value={expression} onChange={e => setExpression(e.target.value)} /></Field>
        <Field label="Description"><Input name="description" maxLength={2000} defaultValue={fn?.description ?? ''} /></Field>
      </form>
      <ErrorBox error={save.error} />
      <form className="space-y-3 rounded-lg border border-outline-variant/40 p-4" onSubmit={e => { e.preventDefault(); attempt.mutate(new FormData(e.currentTarget)) }}>
        <div className="flex flex-wrap items-end gap-3">{names.map(n => <Field key={n} label={n}><Input name={n} className="w-28" /></Field>)}<Button type="submit" disabled={!expression || attempt.isPending}>Try it out</Button>
          {attempt.data && <p role="status" className="pb-2 text-sm">= <strong>{showValue(attempt.data.value)}</strong></p>}</div>
        <ErrorBox error={attempt.error} />
      </form>
    </Dialog>
  )
}

/** Numbers, lists and texts in quotes as JSON, everything else as text; nothing for null. */
function read(text: string): Json {
  if (!text.trim()) return null
  try { return JSON.parse(text) as Json } catch { return text }
}
