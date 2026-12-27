import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { showNumber, showTime } from '@/lib/format'
import { api, ApiError } from '@/lib/http'
import { useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import { Button, Card, Empty, ErrorBox, Field, Input, Loaded, Page, Select, StatusBadge, Table } from '@/ui'

interface Report { id: string; status: string; totalObjects: number; validObjects: number; qualityScore: number | null; error: string | null; createdAt: string; issues: { objectId: string; violations: { field: string; message: string }[] }[] | null }
interface Rule { id: string; propertyName: string; ruleType: string; value: string | null; errorMessage: string }

export default function Quality() {
  const types = useObjectTypes()
  const [chosen, setChosen] = useState('')
  const type = types.data?.find(t => t.apiName === chosen) ?? types.data?.[0]
  const { can } = useSession()
  const manage = can('quality:manage')
  const queries = useQueryClient()
  const path = `/api/v1/quality/${type?.apiName}`
  const report = useQuery({
    queryKey: ['quality', type?.apiName, 'report'], enabled: !!type, refetchInterval: q => q.state.data?.status === 'RUNNING' ? 1500 : false,
    queryFn: () => api<Report>(`${path}/report`).catch(e => { if (e instanceof ApiError && e.status === 404) return null; throw e }),
  })
  const rules = useQuery({ queryKey: ['quality', type?.apiName, 'rules'], enabled: !!type, queryFn: () => api<Rule[]>(`${path}/rules`) })
  const refresh = { onSuccess: () => queries.invalidateQueries({ queryKey: ['quality', type?.apiName] }) }
  const scan = useMutation({ mutationFn: () => api(`${path}/scan`, { method: 'POST' }), ...refresh })
  const add = useMutation({ mutationFn: (f: FormData) => api(`${path}/rules`, { body: { propertyName: f.get('property'), ruleType: f.get('rule'), value: f.get('value') || null, errorMessage: f.get('message') } }), ...refresh })
  const remove = useMutation({ mutationFn: (id: string) => api(`${path}/rules/${id}`, { method: 'DELETE' }), ...refresh })
  if (!type) return <Page title="Data quality"><Loaded query={types}>{() => <Card><Empty>There are no object types yet.</Empty></Card>}</Loaded></Page>
  return (
    <Page title="Data quality" description="Checks the objects against the rules of their type." actions={<>
      <Select aria-label="Object type" className="w-52" value={type.apiName} onChange={e => setChosen(e.target.value)}>{types.data!.map(t => <option key={t.id} value={t.apiName}>{t.displayName}</option>)}</Select>
      {manage && <Button kind="primary" disabled={scan.isPending || report.data?.status === 'RUNNING'} onClick={() => scan.mutate()}>Check now</Button>}</>}>
      <ErrorBox error={scan.error ?? add.error ?? remove.error} />
      <Card title="Last check" padded={false} actions={report.data && <StatusBadge status={report.data.status} />}><Loaded query={report}>{r => !r ? <Empty>These objects were not checked yet.</Empty> : <>
        <p className="px-5 py-4 text-sm">{r.error ?? <>{showNumber(r.validObjects)} of {showNumber(r.totalObjects)} objects are fine{r.qualityScore !== null && ` (${showNumber(r.qualityScore)} %)`}. Checked {showTime(r.createdAt)}.</>}</p>
        {r.issues && r.issues.length > 0 && <Table head={['Object', 'Problems']}>{r.issues.slice(0, 200).map(i => <tr key={i.objectId}><td><Link className="text-blue-300 hover:underline" to={`/objects/${i.objectId}`}>open</Link></td><td>{i.violations.map((v, j) => <p key={j}>{v.field}: {v.message}</p>)}</td></tr>)}</Table>}</>}</Loaded></Card>
      <Card title="Rules" padded={false}>
        <Loaded query={rules}>{list => list.length === 0 ? <Empty>Only the schema counts so far.</Empty> : <Table head={['Property', 'Rule', 'Message', '']}>{list.map(r => (
          <tr key={r.id}><td>{r.propertyName}</td><td>{r.ruleType.replaceAll('_', ' ').toLowerCase()} {r.value}</td><td>{r.errorMessage}</td><td className="text-right">{manage && <Button kind="ghost" onClick={() => remove.mutate(r.id)}>Remove</Button>}</td></tr>))}</Table>}</Loaded>
        {manage && <form className="flex flex-wrap items-end gap-2 border-t border-outline-variant/20 p-5" onSubmit={e => { e.preventDefault(); add.mutate(new FormData(e.currentTarget)) }}>
          <Field label="Property"><Select name="property" className="w-44">{type.properties.map(p => <option key={p.id} value={p.apiName}>{p.displayName}</option>)}</Select></Field>
          <Field label="Rule"><Select name="rule" className="w-36">{['REQUIRED', 'MIN_LENGTH', 'MAX_LENGTH', 'MIN', 'MAX', 'REGEX'].map(r => <option key={r} value={r}>{r.replaceAll('_', ' ').toLowerCase()}</option>)}</Select></Field>
          <Field label="Value"><Input name="value" className="w-32" /></Field><Field label="Message"><Input name="message" required className="w-64" /></Field>
          <Button type="submit" disabled={add.isPending}>Add rule</Button></form>}
      </Card>
    </Page>
  )
}
