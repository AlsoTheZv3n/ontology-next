import { useMutation, useQuery } from '@tanstack/react-query'
import { GitFork } from 'lucide-react'
import { useState, type FormEvent, type ReactNode } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { acceptInvitation, loginConfig, register, resetPassword, signIn } from '@/lib/http'
import { Button, ErrorBox, Field, Input } from '@/ui'

function Frame({ title, children }: { title: string; children: ReactNode }) {
  return (
    <main className="m-auto w-full max-w-sm px-6 py-12">
      <div className="mb-8 flex items-center gap-3"><span className="rounded-lg bg-primary-container p-2"><GitFork size={20} className="text-primary" /></span><span className="font-display text-lg font-bold">NextOntology</span></div>
      <h1 className="mb-5 font-display text-xl font-semibold">{title}</h1>
      {children}
    </main>
  )
}

const values = (e: FormEvent<HTMLFormElement>) => { e.preventDefault(); return Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string> }
const LAST = 'workspace'
const lastWorkspace = () => { try { return localStorage.getItem(LAST) ?? '' } catch { return '' } }

export function Login() {
  const [creating, setCreating] = useState(false)
  const config = useQuery({ queryKey: ['login-config'], queryFn: loginConfig })
  const submit = useMutation({
    mutationFn: async (v: Record<string, string>) => {
      const tenant = v.tenant.trim().toLowerCase()
      if (creating) await register({ tenant, tenantName: v.tenantName, email: v.email, password: v.password })
      else await signIn({ tenant, email: v.email, password: v.password })
      try { localStorage.setItem(LAST, tenant) } catch { /* a convenience only */ }
    },
  })
  return (
    <Frame title={creating ? 'Create a workspace' : 'Sign in'}>
      <form className="space-y-4" onSubmit={e => submit.mutate(values(e))}>
        <Field label="Workspace" hint={creating ? 'Small letters, digits and hyphens' : undefined}><Input name="tenant" required autoComplete="organization" defaultValue={lastWorkspace()} autoFocus /></Field>
        {creating && <Field label="Name of the workspace"><Input name="tenantName" required /></Field>}
        <Field label="E-mail"><Input name="email" type="email" required autoComplete="username" /></Field>
        <Field label="Password" hint={creating ? 'At least 12 characters' : undefined}><Input name="password" type="password" required minLength={creating ? 12 : undefined} autoComplete={creating ? 'new-password' : 'current-password'} /></Field>
        <ErrorBox error={submit.error} />
        <Button type="submit" kind="primary" className="w-full" disabled={submit.isPending}>{creating ? 'Create workspace' : 'Sign in'}</Button>
      </form>
      {config.data?.registrationEnabled && <button type="button" className="mt-5 cursor-pointer text-sm text-blue-300 hover:underline" onClick={() => { setCreating(!creating); submit.reset() }}>{creating ? 'I have a workspace already' : 'Create a workspace'}</button>}
    </Frame>
  )
}

export function SetPassword({ purpose }: { purpose: 'invitation' | 'reset' }) {
  const token = useSearchParams()[0].get('token') ?? ''
  const navigate = useNavigate()
  const submit = useMutation({
    mutationFn: async (v: Record<string, string>) => {
      if (v.password !== v.repeated) throw new Error('The two passwords are different')
      await (purpose === 'invitation' ? acceptInvitation(token, v.password) : resetPassword(token, v.password))
    },
    onSuccess: () => navigate('/', { replace: true }),
  })
  return (
    <Frame title={purpose === 'invitation' ? 'Join the workspace' : 'Choose a new password'}>
      <form className="space-y-4" onSubmit={e => submit.mutate(values(e))}>
        <Field label="Password" hint="At least 12 characters"><Input name="password" type="password" required minLength={12} autoComplete="new-password" autoFocus /></Field>
        <Field label="Repeat it"><Input name="repeated" type="password" required autoComplete="new-password" /></Field>
        <ErrorBox error={submit.error ?? (token ? null : new Error('The link is incomplete'))} />
        <Button type="submit" kind="primary" className="w-full" disabled={submit.isPending || !token}>Continue</Button>
      </form>
    </Frame>
  )
}
