import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { X } from 'lucide-react'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { label, showNumber, showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { operatorName, useMetrics, type Operator } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { ObjectItem } from '@/lib/types'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, Select, Table } from '@/ui'

type Kind = 'CONDITION' | 'MEDICATION' | 'VALUE' | 'AGE' | 'SEX'
interface Criterion {
  kind: Kind; codes?: string[]; system?: string; subcodes?: boolean; active?: boolean; metric?: string; operator?: Operator; value?: number; unit?: string
  from?: number; to?: number; values?: string[]; withinMonths?: number; absent?: boolean
}
interface Definition { criteria: Criterion[] }
interface Cohort { id: string; name: string; description: string | null; definition: Definition }
interface Run {
  id: string; cohortId: string | null; definition: Definition; criteria: string[]; asOf: string; dataAt: string; codes: { system: string | null; code: string; display: string | null }[][]
  patients: number | null; fewerThan: number | null; population: number; fingerprint: string | null
}
const KINDS: Record<Kind, string> = { CONDITION: 'Condition', MEDICATION: 'Medication', VALUE: 'Value', AGE: 'Age', SEX: 'Sex' }
const COMPARED: Operator[] = ['GREATER_THAN', 'GREATER_OR_EQUAL', 'LESS_THAN', 'LESS_OR_EQUAL', 'EQUALS']
const today = () => new Date().toISOString().slice(0, 10)
const count = (r: Run) => r.patients === null ? `fewer than ${r.fewerThan}` : showNumber(r.patients)

/** Groups of patients, defined by criteria. */
export default function Cohorts() {
  const queries = useQueryClient()
  const { can } = useSession()
  const [cohort, setCohort] = useState<Cohort | null>(null)
  const [criteria, setCriteria] = useState<Criterion[]>([])
  const [asOf, setAsOf] = useState(today)
  const saved = useQuery({ queryKey: ['cohorts'], queryFn: () => api<Cohort[]>('/api/v1/cohorts') })
  const runs = useQuery({ queryKey: ['cohorts', 'runs', cohort?.id], queryFn: () => api<Run[]>('/api/v1/cohorts/runs', { query: { cohortId: cohort?.id } }) })
  const open = (c: Cohort | null) => { setCohort(c); setCriteria(c?.definition.criteria ?? []) }
  const changed = !cohort || JSON.stringify(cohort.definition.criteria) !== JSON.stringify(criteria)
  const members = useMutation({ mutationFn: (r: Run) => api<ObjectItem[]>('/api/v1/cohorts/members', { body: { definition: r.definition, asOf: r.asOf, limit: 200 } }) })
  const run = useMutation({
    mutationFn: () => api<Run>('/api/v1/cohorts/runs', { body: { ...(changed ? { definition: { criteria } } : { cohortId: cohort.id }), asOf } }),
    onSuccess: () => { members.reset(); queries.invalidateQueries({ queryKey: ['cohorts', 'runs'] }) },
  })
  const save = useMutation({
    mutationFn: (name: string) => api<Cohort>(cohort?.name === name ? `/api/v1/cohorts/${cohort.id}` : '/api/v1/cohorts', { method: cohort?.name === name ? 'PUT' : 'POST', body: { name, description: null, definition: { criteria } } }),
    onSuccess: c => { open(c); queries.invalidateQueries({ queryKey: ['cohorts'] }) },
  })
  const remove = useMutation({ mutationFn: (id: string) => api(`/api/v1/cohorts/${id}`, { method: 'DELETE' }), onSuccess: () => { open(null); queries.invalidateQueries({ queryKey: ['cohorts'] }) } })
  const latest = run.data
  return (
    <Page title="Cohorts" description="Counts the patients who meet all criteria. For research; this is no basis for decisions about a single person." actions={<>
      <Select aria-label="Saved cohort" className="w-60" value={cohort?.id ?? ''} onChange={e => { run.reset(); members.reset(); open(saved.data?.find(c => c.id === e.target.value) ?? null) }}><option value="">new cohort</option>{saved.data?.map(c => <option key={c.id} value={c.id}>{c.name}</option>)}</Select>
      {cohort && <Button kind="danger" disabled={remove.isPending} onClick={() => { if (confirm(`Delete ${cohort.name} and its results?`)) remove.mutate(cohort.id) }}>Delete</Button>}</>}>
      <ErrorBox error={saved.error ?? run.error ?? save.error ?? remove.error ?? members.error} />
      <Card title="Criteria">
        <CriterionForm onAdd={c => setCriteria([...criteria, c])} />
        <ul className="mt-4 flex flex-wrap gap-2">{criteria.map((c, i) => (
          <li key={i} className="inline-flex items-center gap-1.5 rounded-lg bg-surface-high py-1.5 pl-3 pr-1.5 text-sm">{describe(c)}<button type="button" aria-label={`Remove ${describe(c)}`} className="cursor-pointer rounded p-0.5 text-on-surface-dim hover:bg-surface-bright" onClick={() => setCriteria(criteria.filter((_, j) => j !== i))}><X size={13} /></button></li>))}</ul>
        <div className="mt-5 flex flex-wrap items-end gap-3 border-t border-outline-variant/20 pt-5">
          <Field label="Ages and periods refer to"><Input type="date" value={asOf} max={today()} onChange={e => setAsOf(e.target.value)} className="w-44" /></Field>
          <Button kind="primary" disabled={criteria.length === 0 || !asOf || run.isPending} onClick={() => run.mutate()}>Count patients</Button>
          <form className="ml-auto flex items-end gap-2" onSubmit={e => { e.preventDefault(); save.mutate(String(new FormData(e.currentTarget).get('name')).trim()) }}>
            <Input key={cohort?.id} name="name" aria-label="Name of the cohort" placeholder="Save as" required maxLength={200} defaultValue={cohort?.name} className="w-56" /><Button type="submit" disabled={criteria.length === 0 || save.isPending}>Save</Button></form>
        </div>
      </Card>
      {latest && <Card title="Result" actions={can('cohorts:members') && latest.patients !== 0 && <Button disabled={members.isPending} onClick={() => members.mutate(latest)}>Show the patients</Button>}>
        <p role="status" className="text-sm"><span className="font-display text-3xl font-bold tabular-nums">{count(latest)}</span> of {showNumber(latest.population)} patients</p>
        <dl className="mt-4 grid gap-x-6 gap-y-2 text-sm sm:grid-cols-[180px_1fr]">
          <dt className="text-on-surface-dim">Definition</dt><dd><ul className="space-y-1">{latest.criteria.map((text, i) => <li key={i}><span>{text}</span>{latest.codes[i]?.length > 0 && <Codes codes={latest.codes[i]} />}</li>)}</ul></dd>
          <dt className="text-on-surface-dim">Refers to</dt><dd>{latest.asOf}</dd>
          <dt className="text-on-surface-dim">Data read</dt><dd>{showTime(latest.dataAt)}</dd></dl>
      </Card>}
      {members.data && <Card title={`Patients${members.data.length === 200 ? ', the first 200' : ''}`} padded={false}><Table head={['Patient', 'Born', 'Sex']}>{members.data.map(p => (
        <tr key={p.id}><td><Link className="text-blue-300 hover:underline" to={`/objects/${p.id}`}>{label(p)}</Link></td><td>{String(p.properties.birthYear ?? '–')}</td><td>{String(p.properties.sex ?? '–')}</td></tr>))}</Table></Card>}
      <Card title={cohort ? `Results of ${cohort.name}` : 'Your last results'} padded={false}><Loaded query={runs}>{list => list.length === 0 ? <Empty>Nothing was counted yet.</Empty> : <Table head={['When', 'Patients', 'Definition', 'Refers to', '']}>{list.slice(0, 20).map((r, i) => {
        const before = list.slice(i + 1).find(o => o.asOf === r.asOf && JSON.stringify(o.definition) === JSON.stringify(r.definition))
        return (
          <tr key={r.id}><td className="whitespace-nowrap">{showTime(r.dataAt)}</td><td className="whitespace-nowrap tabular-nums">{count(r)} of {showNumber(r.population)}</td><td className="text-xs">{r.criteria.join('; ')}</td><td className="whitespace-nowrap">{r.asOf}</td>
            <td>{before && r.fingerprint && before.fingerprint && (before.fingerprint === r.fingerprint ? <Badge tone="good">same patients as before</Badge> : <Badge tone="warn">other patients than before</Badge>)}</td></tr>)
      })}</Table>}</Loaded></Card>
    </Page>
  )
}

/** The codes of the data that a criterion covers. */
function Codes({ codes }: { codes: Run['codes'][number] }) {
  return <details className="text-xs text-on-surface-dim"><summary className="cursor-pointer">{codes.length} codes in the data</summary>
    <ul className="mt-1 space-y-0.5">{codes.map(c => <li key={`${c.system}|${c.code}`}><span className="font-mono">{c.code}</span> {c.display}</li>)}</ul></details>
}

function describe(c: Criterion) {
  const period = c.withinMonths ? ` in ${c.withinMonths} months` : ''
  switch (c.kind) {
    case 'CONDITION': case 'MEDICATION': return `${c.absent ? 'no ' : ''}${c.active ? 'active ' : ''}${KINDS[c.kind].toLowerCase()} ${c.codes!.join(' or ')}${c.subcodes === false ? ' exactly' : ''}${period}`
    case 'VALUE': return c.absent ? `no value of ${c.metric}${period}` : c.operator ? `last ${c.metric}${period} ${operatorName(c.operator)} ${c.value}${c.unit ? ` ${c.unit}` : ''}` : `any value of ${c.metric}${period}`
    case 'AGE': return `age ${c.from ?? 0}${c.to === undefined ? ' and older' : ` to ${c.to}`}`
    case 'SEX': return c.values!.join(' or ')
  }
}

function CriterionForm({ onAdd }: { onAdd: (c: Criterion) => void }) {
  const [kind, setKind] = useState<Kind>('CONDITION')
  const [measure, setMeasure] = useState('')
  const metrics = useMetrics('Patient')
  const read = (f: FormData): Criterion => {
    const text = (name: string) => String(f.get(name) ?? '').trim() || undefined, number = (name: string) => text(name) === undefined ? undefined : Number(text(name)), on = (name: string) => f.get(name) === 'on' || undefined
    switch (kind) {
      case 'CONDITION': case 'MEDICATION': return { kind, codes: text('codes')!.split(/[\s,;]+/).filter(Boolean), subcodes: on('subcodes') ? undefined : false, active: on('active'), withinMonths: number('withinMonths'), absent: on('absent') }
      case 'VALUE': return measure === 'NONE' ? { kind, metric: text('metric'), withinMonths: number('withinMonths'), absent: true } : { kind, metric: text('metric'), operator: (measure || undefined) as Operator | undefined, value: number('value'), unit: text('unit'), withinMonths: number('withinMonths') }
      case 'AGE': return { kind, from: number('from'), to: number('to') }
      case 'SEX': return { kind, values: f.getAll('sex').map(String) }
    }
  }
  return (
    <form className="flex flex-wrap items-end gap-3" onSubmit={e => { e.preventDefault(); onAdd(JSON.parse(JSON.stringify(read(new FormData(e.currentTarget))))); e.currentTarget.reset() }}>
      <Field label="Criterion"><Select className="w-36" value={kind} onChange={e => setKind(e.target.value as Kind)}>{Object.entries(KINDS).map(([k, name]) => <option key={k} value={k}>{name}</option>)}</Select></Field>
      {(kind === 'CONDITION' || kind === 'MEDICATION') && <>
        <Field label={kind === 'CONDITION' ? 'Codes, such as E11' : 'Codes, such as A10BA'}><Input name="codes" required pattern="[A-Za-z0-9.\-\/ ,;]+" className="w-52" /></Field>
        <div className="space-y-1 text-sm">{[['subcodes', 'and more specific codes'], ['active', kind === 'CONDITION' ? 'not over' : 'in use'], ['absent', 'patients without it']].map(([name, text]) => <label key={name} className="flex items-center gap-2"><input type="checkbox" name={name} defaultChecked={name === 'subcodes'} />{text}</label>)}</div></>}
      {kind === 'VALUE' && <>
        <Field label="Metric"><Select name="metric" required className="w-56">{metrics.data?.map(m => <option key={m.apiName} value={m.apiName}>{m.displayName}</option>)}</Select></Field>
        <Field label="Last value"><Select className="w-32" value={measure} onChange={e => setMeasure(e.target.value)}><option value="">exists</option><option value="NONE">is missing</option>{COMPARED.map(o => <option key={o} value={o}>{operatorName(o)}</option>)}</Select></Field>
        {measure && measure !== 'NONE' && <><Field label="Number"><Input name="value" type="number" step="any" required className="w-28" /></Field><Field label="Unit"><Input name="unit" className="w-28" /></Field></>}</>}
      {['CONDITION', 'MEDICATION', 'VALUE'].includes(kind) && <Field label="In the last months"><Input name="withinMonths" type="number" min={1} max={1200} placeholder="ever" className="w-28" /></Field>}
      {kind === 'AGE' && <><Field label="From"><Input name="from" type="number" min={0} max={150} required className="w-24" /></Field><Field label="To"><Input name="to" type="number" min={0} max={150} className="w-24" /></Field></>}
      {kind === 'SEX' && <div className="flex gap-4 pb-2 text-sm">{['female', 'male', 'other', 'unknown'].map(s => <label key={s} className="flex items-center gap-2"><input type="checkbox" name="sex" value={s} defaultChecked={s === 'female'} />{s}</label>)}</div>}
      <Button type="submit">Add</Button>
    </form>
  )
}
