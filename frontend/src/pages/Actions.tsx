import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { showTime, showValue } from '@/lib/format'
import { gql } from '@/lib/http'
import { useSession } from '@/lib/session'
import type { ActionEntry } from '@/lib/types'
import { Badge, Button, Card, Empty, ErrorBox, Input, Loaded, Page, StatusBadge, Table } from '@/ui'

const FIELDS = 'id actionType objectId status performedBy performedAt beforeState afterState reasoning decidedBy errorMessage'

export default function Actions() {
  const pending = useQuery({ queryKey: ['actions', 'waiting'], queryFn: () => gql<{ getPendingActions: ActionEntry[] }>(`{ getPendingActions(limit: 100) { ${FIELDS} } }`).then(d => d.getPendingActions) })
  const log = useQuery({ queryKey: ['actions', 'log'], queryFn: () => gql<{ getActionLog: ActionEntry[] }>(`{ getActionLog(limit: 100) { ${FIELDS} } }`).then(d => d.getActionLog) })
  return (
    <Page title="Approvals" description="Changes that need a second look before they take effect, and what was decided.">
      <Loaded query={pending}>{list => list.length === 0 ? <Card><Empty>Nothing is waiting for approval.</Empty></Card> : list.map(a => <Pending key={a.id} action={a} />)}</Loaded>
      <Card title="Log" padded={false}><Loaded query={log}>{list => list.length === 0 ? <Empty>No action was executed yet.</Empty> : <Table head={['When', 'Action', 'Object', 'By', 'Decided by', 'State']}>{list.map(a => (
        <tr key={a.id}>
          <td className="whitespace-nowrap">{showTime(a.performedAt)}</td><td>{a.actionType}</td>
          <td>{a.objectId ? <Link className="text-blue-300 hover:underline" to={`/objects/${a.objectId}`}>open</Link> : '–'}</td>
          <td>{a.performedBy}</td><td>{a.decidedBy ?? '–'}</td><td><StatusBadge status={a.status} />{a.errorMessage && <p className="mt-1 text-xs text-error">{a.errorMessage}</p>}</td>
        </tr>))}</Table>}</Loaded></Card>
    </Page>
  )
}

/** The properties that an action changes, before and after. */
export function Changes({ action }: { action: Pick<ActionEntry, 'beforeState' | 'afterState'> }) {
  const before = action.beforeState ?? {}, after = action.afterState ?? {}
  const names = [...new Set([...Object.keys(before), ...Object.keys(after)])].filter(n => JSON.stringify(before[n]) !== JSON.stringify(after[n]))
  if (names.length === 0) return <p className="text-sm text-on-surface-dim">It changes no property.</p>
  return <Table head={['Property', 'Now', 'Afterwards']}>{names.map(n => <tr key={n}><td>{n}</td><td className="text-on-surface-dim">{showValue(before[n])}</td><td className="font-medium">{showValue(after[n])}</td></tr>)}</Table>
}

function Pending({ action }: { action: ActionEntry }) {
  const queries = useQueryClient()
  const { can, user } = useSession()
  const [comment, setComment] = useState('')
  const decide = useMutation({
    mutationFn: (approved: boolean) => gql('mutation($id: ID!, $approved: Boolean!, $comment: String) { decideAction(id: $id, approved: $approved, comment: $comment) { status message } }', { id: action.id, approved, comment: comment || null }),
    onSettled: () => queries.invalidateQueries({ queryKey: ['actions'] }),
  })
  return (
    <Card title={action.actionType} actions={<><Badge tone="warn">waiting</Badge>{action.objectId && <Link className="text-sm text-blue-300 hover:underline" to={`/objects/${action.objectId}`}>Open object</Link>}</>}>
      <p className="mb-3 text-sm text-on-surface-variant">Requested by {action.performedBy === user.email ? 'you' : action.performedBy}, {showTime(action.performedAt)}</p>
      {action.reasoning && <p className="mb-3 text-sm">{action.reasoning}</p>}
      <Changes action={action} />
      {can('actions:approve') && <div className="mt-4 flex flex-wrap items-center gap-2">
        <Input aria-label="Comment" placeholder="Comment (optional)" className="max-w-sm" value={comment} onChange={e => setComment(e.target.value)} />
        <Button kind="primary" disabled={decide.isPending} onClick={() => decide.mutate(true)}>Approve</Button>
        <Button kind="danger" disabled={decide.isPending} onClick={() => decide.mutate(false)}>Reject</Button>
      </div>}
      <div className="mt-3"><ErrorBox error={decide.error} /></div>
    </Card>
  )
}
