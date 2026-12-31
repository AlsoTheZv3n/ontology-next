import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Plus } from 'lucide-react'
import { useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { showTime, triggerText } from '@/lib/format'
import { api } from '@/lib/http'
import { useSession } from '@/lib/session'
import type { Json, WorkflowDefinition } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Loaded, Page, Table, Textarea } from '@/ui'

const EXAMPLE = { name: 'New workflow', trigger: { type: 'MANUAL' }, steps: [{ type: 'LOG', message: 'Started' }] }

export default function Workflows() {
  const { can } = useSession()
  const [creating, setCreating] = useState(false)
  const list = useQuery({ queryKey: ['workflows'], queryFn: () => api<WorkflowDefinition[]>('/api/v1/workflows') })
  return (
    <Page title="Workflows" description="What happens by itself when an object changes, or at a certain time." actions={can('workflows:manage') && <Button kind="primary" onClick={() => setCreating(true)}><Plus size={16} />New</Button>}>
      <Card padded={false}><Loaded query={list}>{all => all.length === 0 ? <Empty>There are no workflows.</Empty> : <Table head={['Name', 'Starts', 'Steps', 'Next run', '']}>{all.map(w => (
        <tr key={w.id}><td><Link className="font-medium text-blue-300 hover:underline" to={`/workflows/${w.id}`}>{w.name}</Link></td><td>{triggerText(w.trigger)}</td><td>{w.steps.length}</td><td>{showTime(w.nextRunAt)}</td><td>{!w.active && <Badge>switched off</Badge>}</td></tr>))}</Table>}</Loaded></Card>
      {creating && <WorkflowEditor onClose={() => setCreating(false)} />}
    </Page>
  )
}

/** A workflow in the form of docs/workflows.md. */
export function WorkflowEditor({ workflow, onClose }: { workflow?: WorkflowDefinition; onClose: () => void }) {
  const navigate = useNavigate()
  const queries = useQueryClient()
  const { name, description, trigger, steps, active } = workflow ?? { ...EXAMPLE, description: null, active: true }
  const filled = Object.fromEntries(Object.entries(trigger).filter(([, v]) => v !== null))
  const [text, setText] = useState(JSON.stringify({ name, ...(description ? { description } : {}), trigger: filled, steps, active }, null, 2))
  const save = useMutation({
    mutationFn: async () => {
      let body: Json
      try { body = JSON.parse(text) as Json } catch (e) { throw new Error(`This is not valid JSON: ${(e as Error).message}`, { cause: e }) }
      return api<WorkflowDefinition>(workflow ? `/api/v1/workflows/${workflow.id}` : '/api/v1/workflows', { method: workflow ? 'PUT' : 'POST', body })
    },
    onSuccess: w => { queries.invalidateQueries({ queryKey: ['workflows'] }); onClose(); navigate(`/workflows/${w.id}`) },
  })
  return (
    <Dialog title={workflow ? `Change ${workflow.name}` : 'New workflow'} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={save.isPending} onClick={() => save.mutate()}>Save</Button></>}>
      <Field label="Definition" hint="Triggers and steps are described in docs/workflows.md"><Textarea rows={20} spellCheck={false} className="font-mono text-xs" value={text} onChange={e => setText(e.target.value)} /></Field>
      <ErrorBox error={save.error} />
    </Dialog>
  )
}
