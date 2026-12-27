import { useMutation } from '@tanstack/react-query'
import { useEffect, useRef, useState } from 'react'
import { gql } from '@/lib/http'
import type { ActionEntry } from '@/lib/types'
import { Badge, Button, Card, ErrorBox, Page, StatusBadge, Textarea } from '@/ui'
import { Changes } from './Actions'

interface Answer { sessionId: string; message: string; toolCalls: { tool: string; durationMs: number; error: string | null }[]; pendingApprovals: ActionEntry[]; inputTokens: number; outputTokens: number; cost: number | null }
interface Entry { question: string; answer?: Answer }

const CHAT = `mutation($s: ID, $m: String!) { agentChat(sessionId: $s, message: $m) { sessionId message inputTokens outputTokens cost toolCalls { tool durationMs error }
  pendingApprovals { id actionType objectId status performedBy performedAt beforeState afterState reasoning } } }`

export default function Agent() {
  const [entries, setEntries] = useState<Entry[]>([])
  const [text, setText] = useState('')
  const [session, setSession] = useState<string | null>(null)
  const end = useRef<HTMLDivElement>(null)
  const ask = useMutation({
    mutationFn: (question: string) => gql<{ agentChat: Answer }>(CHAT, { s: session, m: question }).then(d => d.agentChat),
    onMutate: question => { setEntries(e => [...e, { question }]); setText('') },
    onSuccess: answer => { setSession(answer.sessionId); setEntries(e => [...e.slice(0, -1), { ...e[e.length - 1], answer }]) },
    onError: (_, question) => { setEntries(e => e.slice(0, -1)); setText(question) },
  })
  useEffect(() => { end.current?.scrollIntoView?.({ behavior: 'smooth' }) }, [entries])
  const send = () => { if (text.trim() && !ask.isPending) ask.mutate(text.trim()) }
  return (
    <Page title="Agent" description="Answers questions from the data of the workspace and names the sources. Changes only happen after you agree." actions={entries.length > 0 && <Button onClick={() => { setEntries([]); setSession(null) }}>New conversation</Button>}>
      <div className="space-y-5">
        {entries.map((e, i) => (
          <div key={i} className="space-y-3">
            <p className="ml-auto w-fit max-w-2xl whitespace-pre-wrap rounded-xl bg-accent/20 px-4 py-2.5 text-sm">{e.question}</p>
            {e.answer ? <Card>
              <p className="whitespace-pre-wrap text-sm leading-relaxed">{e.answer.message}</p>
              {e.answer.pendingApprovals.map(a => <Proposal key={a.id} session={e.answer!.sessionId} action={a} />)}
              <div className="mt-4 flex flex-wrap items-center gap-2 text-xs text-on-surface-dim">
                {e.answer.toolCalls.map((t, j) => <Badge key={j} tone={t.error ? 'bad' : 'neutral'}>{t.tool}</Badge>)}
                <span>{e.answer.inputTokens + e.answer.outputTokens} tokens{e.answer.cost !== null && `, ${e.answer.cost.toFixed(4)}`}</span>
              </div>
            </Card> : <p role="status" className="text-sm text-on-surface-dim">Looking through the data …</p>}
          </div>))}
        <div ref={end} />
      </div>
      <ErrorBox error={ask.error} />
      <form className="flex items-end gap-3" onSubmit={e => { e.preventDefault(); send() }}>
        <Textarea aria-label="Question" rows={2} value={text} onChange={e => setText(e.target.value)} placeholder="Which companies grew by more than 10 % last year?"
          onKeyDown={e => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send() } }} />
        <Button type="submit" kind="primary" disabled={ask.isPending || !text.trim()}>Ask</Button>
      </form>
    </Page>
  )
}

function Proposal({ session, action }: { session: string; action: ActionEntry }) {
  const decide = useMutation({
    mutationFn: (approved: boolean) => gql<{ confirmAgentAction: { status: string; message: string | null } }>('mutation($s: ID!, $a: ID!, $approved: Boolean!) { confirmAgentAction(sessionId: $s, approvalId: $a, approved: $approved) { status message } }',
      { s: session, a: action.id, approved }).then(d => d.confirmAgentAction),
  })
  return (
    <div className="mt-4 rounded-lg border border-warning/30 p-4">
      <p className="mb-2 text-sm font-medium">Proposed: {action.actionType}</p>
      {action.reasoning && <p className="mb-2 text-sm text-on-surface-dim">{action.reasoning}</p>}
      <Changes action={action} />
      <div className="mt-3 flex items-center gap-2">{decide.data ? <StatusBadge status={decide.data.status} /> : <>
        <Button kind="primary" disabled={decide.isPending} onClick={() => decide.mutate(true)}>Do it</Button><Button disabled={decide.isPending} onClick={() => decide.mutate(false)}>Do not</Button></>}</div>
      <div className="mt-2"><ErrorBox error={decide.error} /></div>
    </div>
  )
}
