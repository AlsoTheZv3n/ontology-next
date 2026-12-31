import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { showTime } from '@/lib/format'
import { api } from '@/lib/http'
import { Button, Dialog, ErrorBox, Field, Input, Select } from '@/ui'

interface Mine { profile: string | null; description: string | null; purpose: string | null; emergencyPossible: boolean; emergencyUntil: string | null }

/** Tells somebody whose data profile hides something that it does, and lifts it in an emergency. */
export function DataAccess() {
  const queries = useQueryClient()
  const [asking, setAsking] = useState(false)
  const mine = useQuery({ queryKey: ['me', 'data-profile'], queryFn: () => api<Mine>('/api/v1/me/data-profile'), refetchInterval: 60_000 })
  const done = { onSuccess: () => { setAsking(false); queries.invalidateQueries() } }
  const begin = useMutation({ mutationFn: (f: FormData) => api('/api/v1/me/emergency-access', { body: { reason: f.get('reason'), minutes: Number(f.get('minutes')) } }), ...done })
  const end = useMutation({ mutationFn: () => api('/api/v1/me/emergency-access', { method: 'DELETE' }), ...done })
  if (!mine.data?.profile) return null
  const { profile, description, purpose, emergencyPossible, emergencyUntil } = mine.data
  return (
    <div className={`flex flex-wrap items-center gap-3 border-b px-8 py-2 text-xs ${emergencyUntil ? 'border-error/30 bg-error/10 text-error' : 'border-outline-variant/20 text-on-surface-dim'}`}>
      {emergencyUntil ? <><span role="status">Emergency access until {showTime(emergencyUntil)}. All data is visible, and everything you open is recorded.</span><Button kind="danger" disabled={end.isPending} onClick={() => end.mutate()}>End it</Button></>
        : <><span title={description ?? undefined}>You see data as «{profile}»{purpose && `, for ${purpose}`}. Some of it may be hidden.</span>{emergencyPossible && <Button kind="ghost" onClick={() => setAsking(true)}>Emergency access</Button>}</>}
      <ErrorBox error={end.error} />
      {asking && <Dialog title="Emergency access" onClose={() => setAsking(false)} footer={<><Button onClick={() => setAsking(false)}>Cancel</Button><Button kind="danger" type="submit" form="emergency" disabled={begin.isPending}>Show all data</Button></>}>
        <form id="emergency" className="space-y-4" onSubmit={e => { e.preventDefault(); begin.mutate(new FormData(e.currentTarget)) }}>
          <p className="text-sm">The owners of this workspace are told at once. Everything you open is recorded with your reason.</p>
          <Field label="Reason" hint="At least 10 characters"><Input name="reason" required minLength={10} maxLength={500} /></Field>
          <Field label="For"><Select name="minutes" defaultValue="60"><option value="30">30 minutes</option><option value="60">1 hour</option><option value="240">4 hours</option></Select></Field>
        </form>
        <ErrorBox error={begin.error} />
      </Dialog>}
    </div>
  )
}
