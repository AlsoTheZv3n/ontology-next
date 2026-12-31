import { X } from 'lucide-react'
import { createContext, useContext, useEffect, useId, useRef, type ButtonHTMLAttributes, type InputHTMLAttributes, type ReactNode, type SelectHTMLAttributes, type TextareaHTMLAttributes } from 'react'
import { ApiError } from '@/lib/http'

export function Page({ title, description, actions, children }: { title: ReactNode; description?: ReactNode; actions?: ReactNode; children: ReactNode }) {
  return (
    <div className="mx-auto w-full max-w-7xl px-8 py-7">
      <header className="mb-6 flex flex-wrap items-start justify-between gap-4">
        <div className="min-w-0">
          <h1 className="font-display text-2xl font-bold tracking-tight text-on-surface">{title}</h1>
          {description && <p className="mt-1 max-w-3xl text-sm text-on-surface-dim">{description}</p>}
        </div>
        {actions && <div className="flex flex-wrap items-center gap-2">{actions}</div>}
      </header>
      <div className="space-y-5">{children}</div>
    </div>
  )
}

export function Card({ title, actions, children, padded = true }: { title?: ReactNode; actions?: ReactNode; children: ReactNode; padded?: boolean }) {
  return (
    <section className="overflow-hidden rounded-xl border border-outline-variant/30 bg-surface-low">
      {(title || actions) && (
        <div className="flex min-h-12 items-center justify-between gap-3 border-b border-outline-variant/20 px-5 py-2.5">
          <h2 className="font-display text-sm font-semibold text-on-surface">{title}</h2>
          <div className="flex items-center gap-2">{actions}</div>
        </div>
      )}
      <div className={padded ? 'p-5' : ''}>{children}</div>
    </section>
  )
}

const KINDS = {
  primary: 'bg-accent text-white hover:bg-accent-dim', plain: 'bg-surface-high text-on-surface hover:bg-surface-highest',
  danger: 'bg-error/15 text-error hover:bg-error/25', ghost: 'text-on-surface-variant hover:bg-surface-high',
}

export function Button({ kind = 'plain', className = '', ...props }: ButtonHTMLAttributes<HTMLButtonElement> & { kind?: keyof typeof KINDS }) {
  return <button type="button" {...props} className={`inline-flex h-9 cursor-pointer items-center justify-center gap-2 whitespace-nowrap rounded-lg px-3.5 text-sm font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50 ${KINDS[kind]} ${className}`} />
}

const FIELD = 'rounded-lg border border-outline-variant/50 bg-surface-dim px-3 text-sm text-on-surface placeholder:text-on-surface-dim/60 focus:border-accent'
const field = (className: string, more: string) => `${FIELD} ${more} ${/(^|\s)w-/.test(className) ? '' : 'w-full'} ${className}`
/** Connects a control with the label and the hint of the field around it. */
const InField = createContext<{ id?: string; 'aria-describedby'?: string }>({})

export const Input = ({ className = '', ...p }: InputHTMLAttributes<HTMLInputElement>) => <input {...useContext(InField)} {...p} className={field(className, 'h-9')} />
export const Select = ({ className = '', ...p }: SelectHTMLAttributes<HTMLSelectElement>) => <select {...useContext(InField)} {...p} className={field(className, 'h-9')} />
export const Textarea = ({ className = '', ...p }: TextareaHTMLAttributes<HTMLTextAreaElement>) => <textarea {...useContext(InField)} rows={4} {...p} className={field(className, 'py-2')} />

export function Field({ label, hint, error, children }: { label: string; hint?: ReactNode; error?: string; children: ReactNode }) {
  const id = useId(), note = error || hint
  return (
    <div>
      <label htmlFor={id} className="mb-1 block text-xs font-medium text-on-surface-variant">{label}</label>
      <InField value={{ id, 'aria-describedby': note ? `${id}-note` : undefined }}>{children}</InField>
      {note && <span id={`${id}-note`} className={`mt-1 block text-xs ${error ? 'text-error' : 'text-on-surface-dim'}`}>{note}</span>}
    </div>
  )
}

const TONES = { neutral: 'bg-surface-highest text-on-surface-variant', good: 'bg-success/15 text-success', warn: 'bg-warning/15 text-warning', bad: 'bg-error/15 text-error', info: 'bg-accent/20 text-blue-300' }
export type Tone = keyof typeof TONES
export const Badge = ({ tone = 'neutral', children }: { tone?: Tone; children: ReactNode }) =>
  <span className={`inline-flex items-center rounded-md px-2 py-0.5 text-xs font-medium ${TONES[tone]}`}>{children}</span>

export function StatusBadge({ status }: { status: string }) {
  const tone: Tone = ['SUCCESS', 'COMPLETED', 'EXECUTED', 'ACTIVE', 'PASSED'].includes(status) ? 'good' : ['FAILED', 'DEAD', 'NEEDS_AUTHORIZATION'].includes(status) ? 'bad'
    : ['PARTIAL', 'PENDING_APPROVAL', 'WAITING'].includes(status) ? 'warn' : ['RUNNING', 'QUEUED', 'PENDING'].includes(status) ? 'info' : 'neutral'
  return <Badge tone={tone}>{status.replaceAll('_', ' ').toLowerCase()}</Badge>
}

export function ErrorBox({ error }: { error: unknown }) {
  if (!error) return null
  const details = error instanceof ApiError ? error.details : []
  return (
    <div role="alert" className="rounded-lg border border-error/30 bg-error/10 px-4 py-3 text-sm text-error">
      {error instanceof Error ? error.message : 'Something went wrong'}
      {details.length > 0 && <ul className="mt-1 list-inside list-disc text-xs">{details.map((d, i) => <li key={i}>{typeof d === 'string' ? d : `${d.field} ${d.message}`}</li>)}</ul>}
    </div>
  )
}

export const Loading = () => <div role="status" className="flex items-center gap-3 p-5 text-sm text-on-surface-dim"><span className="size-4 animate-spin rounded-full border-2 border-outline-variant border-t-accent" />Loading</div>
export const Empty = ({ children }: { children: ReactNode }) => <p className="px-5 py-8 text-center text-sm text-on-surface-dim">{children}</p>

/** Shows what a query has: its data, or why there is none. */
export function Loaded<T>({ query, children }: { query: { data: T | undefined; error: unknown; isPending: boolean }; children: (data: T) => ReactNode }) {
  if (query.data !== undefined) return <>{children(query.data)}</>
  return query.error ? <div className="p-5"><ErrorBox error={query.error} /></div> : <Loading />
}

export function Table({ head, children }: { head: ReactNode[]; children: ReactNode }) {
  return (
    <div className="overflow-x-auto">
      <table className="w-full text-left text-sm">
        <thead><tr className="border-b border-outline-variant/30 text-xs text-on-surface-dim">{head.map((h, i) => <th key={i} className="whitespace-nowrap px-5 py-2.5 font-medium">{h}</th>)}</tr></thead>
        <tbody className="divide-y divide-outline-variant/15 [&_td]:px-5 [&_td]:py-2.5 [&_td]:align-top [&_tr:hover]:bg-surface-container/60">{children}</tbody>
      </table>
    </div>
  )
}

export function Dialog({ title, onClose, children, footer }: { title: string; onClose: () => void; children: ReactNode; footer?: ReactNode }) {
  const element = useRef<HTMLDialogElement>(null)
  useEffect(() => { if (!element.current?.open) element.current?.showModal?.() }, [])
  return (
    <dialog ref={element} aria-label={title} onCancel={e => { e.preventDefault(); onClose() }}
      className="m-auto max-h-[88vh] w-[min(640px,94vw)] overflow-hidden rounded-2xl border border-outline-variant/40 bg-surface-container text-on-surface shadow-2xl backdrop:bg-black/60">
      <div className="flex max-h-[88vh] flex-col">
        <div className="flex items-center justify-between border-b border-outline-variant/20 px-6 py-4">
          <h2 className="font-display text-base font-semibold">{title}</h2>
          <button type="button" aria-label="Close" onClick={onClose} className="cursor-pointer rounded-md p-1 text-on-surface-dim hover:bg-surface-high"><X size={18} /></button>
        </div>
        <div className="space-y-4 overflow-y-auto px-6 py-5">{children}</div>
        {footer && <div className="flex justify-end gap-2 border-t border-outline-variant/20 px-6 py-4">{footer}</div>}
      </div>
    </dialog>
  )
}

export function Tabs<T extends string>({ tabs, value, onChange }: { tabs: readonly (readonly [T, string])[]; value: T; onChange: (t: T) => void }) {
  return (
    <div role="tablist" className="flex gap-1 border-b border-outline-variant/30">
      {tabs.map(([id, name]) => (
        <button key={id} type="button" role="tab" aria-selected={value === id} onClick={() => onChange(id)}
          className={`-mb-px cursor-pointer border-b-2 px-3.5 py-2 text-sm font-medium ${value === id ? 'border-accent text-on-surface' : 'border-transparent text-on-surface-dim hover:text-on-surface'}`}>{name}</button>
      ))}
    </div>
  )
}
