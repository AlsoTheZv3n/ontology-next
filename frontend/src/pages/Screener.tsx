import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { X } from 'lucide-react'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { showAmount, showDay, showNumber, showValue } from '@/lib/format'
import { api } from '@/lib/http'
import { operatorName, useMetrics, useObjectTypes, type Operator } from '@/lib/schema'
import type { Json, Metric, ScreenColumn, ScreenResult } from '@/lib/types'
import { Badge, Button, Card, Empty, ErrorBox, Field, Input, Loading, Page, Select, Table } from '@/ui'
import { FilterForm } from './Objects'

interface Filter { property: string; operator: Operator; value: Json }
interface Condition { column: ScreenColumn; operator: Operator; value: number }
export interface Screen { objectType: string; filters: Filter[]; conditions: Condition[]; columns: ScreenColumn[]; sortBy: ScreenColumn | null; descending: boolean }
interface SavedSearch { id: string; name: string; query: Json; shared: boolean; owner: string }

const PAGE = 50
const key = (c: ScreenColumn) => `${c.metric}|${c.measure}|${c.frequency ?? ''}`
const same = (a: ScreenColumn | null, b: ScreenColumn) => !!a && key(a) === key(b)
const isScreen = (q: Json): boolean => typeof q === 'object' && q !== null && !Array.isArray(q) && typeof q.objectType === 'string' && Array.isArray(q.conditions) && Array.isArray(q.columns) && Array.isArray(q.filters)

/** Objects by their properties and the last values of their metrics. */
export default function Screener() {
  const queries = useQueryClient()
  const types = useObjectTypes()
  const allMetrics = useMetrics()
  const [screen, setScreen] = useState<Screen | null>(null)
  const [offset, setOffset] = useState(0)
  const saved = useQuery({ queryKey: ['saved-searches'], queryFn: () => api<SavedSearch[]>('/api/v1/saved-searches'), select: l => l.filter(s => isScreen(s.query)) })
  const own = (name: string) => allMetrics.data?.filter(m => m.objectType === name).length ?? 0
  const first = types.data && allMetrics.data && [...types.data].sort((a, b) => own(b.apiName) - own(a.apiName))[0]
  const current: Screen | null = screen ?? (first ? { objectType: first.apiName, filters: [], conditions: [], columns: [], sortBy: null, descending: true } : null)
  const type = types.data?.find(t => t.apiName === current?.objectType)
  const metrics = (allMetrics.data ?? []).filter(m => !m.objectType || m.objectType === current?.objectType)
  const result = useQuery({
    queryKey: ['screen', current, offset], enabled: !!current && (current.columns.length > 0 || current.conditions.length > 0), placeholderData: keepPreviousData,
    queryFn: ({ signal }) => api<ScreenResult>('/api/v1/screen', { body: { ...current, limit: PAGE, offset }, signal }),
  })
  const save = useMutation({ mutationFn: (f: FormData) => api('/api/v1/saved-searches', { body: { name: f.get('name'), query: current, shared: f.get('shared') === 'on' } }), onSuccess: () => queries.invalidateQueries({ queryKey: ['saved-searches'] }) })
  const forget = useMutation({ mutationFn: (id: string) => api(`/api/v1/saved-searches/${id}`, { method: 'DELETE' }), onSuccess: () => queries.invalidateQueries({ queryKey: ['saved-searches'] }) })
  if (!types.data || !allMetrics.data) return <Page title="Screener">{types.error || allMetrics.error ? <ErrorBox error={types.error ?? allMetrics.error} /> : <Loading />}</Page>
  if (!current || !type) return <Page title="Screener"><Card><Empty>There are no object types yet.</Empty></Card></Page>
  const change = (part: Partial<Screen>) => { setScreen({ ...current, ...part }); setOffset(0) }
  const name = (c: ScreenColumn) => `${metrics.find(m => m.apiName === c.metric)?.displayName ?? c.metric}${c.measure === 'CHANGE' ? ', change in a year' : ''}${c.frequency ? ` (${c.frequency.toLowerCase()})` : ''}`
  const rows = result.data
  return (
    <Page title="Screener" description="Finds objects by their properties and their last figures. Amounts are not converted between currencies." actions={
      <Select aria-label="Object type" className="w-52" value={type.apiName} onChange={e => { setScreen({ objectType: e.target.value, filters: [], conditions: [], columns: [], sortBy: null, descending: true }); setOffset(0) }}>{types.data.map(t => <option key={t.id} value={t.apiName}>{t.displayName}</option>)}</Select>}>
      {saved.data && saved.data.length > 0 && <div className="flex flex-wrap gap-2">{saved.data.map(s => (
        <span key={s.id} className="inline-flex items-center gap-1 rounded-lg bg-surface-high pl-3 pr-1 text-sm">
          <button type="button" className="cursor-pointer py-1.5" onClick={() => { setScreen(s.query as unknown as Screen); setOffset(0) }}>{s.name}</button>
          <button type="button" aria-label={`Forget ${s.name}`} className="cursor-pointer rounded p-1 text-on-surface-dim hover:bg-surface-bright" onClick={() => forget.mutate(s.id)}><X size={13} /></button></span>))}</div>}
      <Card title="Conditions">
        <div className="space-y-4">
          {metrics.length > 0 ? <ConditionForm key={type.id} metrics={metrics} onAdd={c => change({ conditions: [...current.conditions, c] })} onShow={c => { if (!current.columns.some(o => same(o, c))) change({ columns: [...current.columns, c] }) }} />
            : <p className="text-sm text-on-surface-dim">{type.displayName} has no metrics.</p>}
          <FilterForm key={type.apiName} properties={type.properties} onAdd={f => change({ filters: [...current.filters, f] })} />
          <div className="flex flex-wrap gap-2">
            {current.conditions.map((c, i) => <Chip key={i} onRemove={() => change({ conditions: current.conditions.filter((_, j) => j !== i) })}>{name(c.column)} {operatorName(c.operator)} {showNumber(c.value)}{c.column.measure === 'CHANGE' && ' %'}</Chip>)}
            {current.filters.map((f, i) => <Chip key={`f${i}`} onRemove={() => change({ filters: current.filters.filter((_, j) => j !== i) })}>{f.property} {operatorName(f.operator)} {f.operator !== 'IS_NULL' && showValue(f.value)}</Chip>)}
            {current.columns.map((c, i) => <Chip key={key(c)} onRemove={() => change({ columns: current.columns.filter((_, j) => j !== i) })}>show {name(c)}</Chip>)}
          </div>
        </div>
      </Card>
      <ErrorBox error={result.error ?? save.error ?? forget.error} />
      <Card padded={false} title={rows ? `${showNumber(rows.totalCount)} objects` : 'Result'} actions={rows && <>
        <form className="flex items-center gap-2" onSubmit={e => { e.preventDefault(); save.mutate(new FormData(e.currentTarget)); e.currentTarget.reset() }}>
          <Input name="name" aria-label="Name of the search" placeholder="Save as" required className="w-40" /><label className="flex items-center gap-1.5 text-xs"><input type="checkbox" name="shared" />for all</label><Button type="submit">Save</Button></form>
        <Button disabled={offset === 0} onClick={() => setOffset(offset - PAGE)}>Previous</Button><Button disabled={offset + PAGE >= rows.totalCount} onClick={() => setOffset(offset + PAGE)}>Next</Button></>}>
        {!rows ? result.isFetching ? <Loading /> : <Empty>Add a condition or choose a figure to show.</Empty> : rows.rows.length === 0 ? <Empty>No object matches.</Empty> : <>
          {rows.currencies.length > 1 && <p className="px-5 pt-4 text-xs text-warning">Amounts in {rows.currencies.join(', ')} are compared as numbers.</p>}
          <Table head={['Object', ...rows.columns.map(c => <button key={key(c)} type="button" className="cursor-pointer hover:text-on-surface" onClick={() => change({ sortBy: c, descending: same(current.sortBy, c) ? !current.descending : true })}>{name(c)}{same(current.sortBy, c) && (current.descending ? ' ↓' : ' ↑')}</button>)]}>{rows.rows.map(r => (
            <tr key={r.id}><td><Link className="font-medium text-blue-300 hover:underline" to={`/objects/${r.id}`}>{r.label}</Link></td>
              {r.cells.map((c, i) => <td key={i} className="whitespace-nowrap tabular-nums">{c.value === null ? '–' : <>
                {rows.columns[i].measure === 'CHANGE' ? `${showNumber(Math.round(c.value * 100) / 100)} %` : showAmount({ value: c.value, currency: c.currency, unit: c.unit })}
                <span className="block text-xs text-on-surface-dim" title={c.reference ?? undefined}>{showDay(c.end)}{c.source && ` · ${c.source}`} {c.stale && <Badge tone="warn">old</Badge>}</span></>}</td>)}</tr>))}</Table></>}
      </Card>
    </Page>
  )
}

function Chip({ children, onRemove }: { children: React.ReactNode; onRemove: () => void }) {
  return <span className="inline-flex items-center gap-1.5 rounded-lg bg-surface-highest py-1 pl-3 pr-1.5 text-xs">{children}<button type="button" aria-label="Remove" onClick={onRemove} className="cursor-pointer rounded p-0.5 hover:bg-surface-bright"><X size={13} /></button></span>
}

function ConditionForm({ metrics, onAdd, onShow }: { metrics: Metric[]; onAdd: (c: Condition) => void; onShow: (c: ScreenColumn) => void }) {
  const [column, setColumn] = useState<ScreenColumn>({ metric: metrics[0].apiName, measure: 'VALUE', frequency: null })
  const chosen = metrics.some(m => m.apiName === column.metric) ? column : { ...column, metric: metrics[0].apiName }
  return (
    <form className="flex flex-wrap items-end gap-2" onSubmit={e => {
      e.preventDefault()
      const f = new FormData(e.currentTarget), text = String(f.get('value')).replace(/['’\s]/g, '')
      if (text !== '' && Number.isFinite(Number(text))) { onAdd({ column: chosen, operator: f.get('operator') as Operator, value: Number(text) }); (e.currentTarget.elements.namedItem('value') as HTMLInputElement).value = '' }
    }}>
      <Field label="Figure"><Select className="w-52" value={chosen.metric} onChange={e => setColumn({ ...chosen, metric: e.target.value })}>{metrics.map(m => <option key={m.apiName} value={m.apiName}>{m.displayName}</option>)}</Select></Field>
      <Field label="As"><Select className="w-44" value={chosen.measure} onChange={e => setColumn({ ...chosen, measure: e.target.value as ScreenColumn['measure'] })}><option value="VALUE">last value</option><option value="CHANGE">change in a year, %</option></Select></Field>
      <Field label="Condition"><Select name="operator" className="w-20">{(['GREATER_THAN', 'GREATER_OR_EQUAL', 'LESS_THAN', 'LESS_OR_EQUAL', 'EQUALS'] as const).map(o => <option key={o} value={o}>{operatorName(o)}</option>)}</Select></Field>
      <Field label="Value"><Input name="value" inputMode="decimal" className="w-36" /></Field>
      <Button type="submit">Add condition</Button><Button onClick={() => onShow(chosen)}>Only show it</Button>
    </form>
  )
}
