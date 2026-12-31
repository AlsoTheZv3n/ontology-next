import { useMutation, useQueryClient } from '@tanstack/react-query'
import { X } from 'lucide-react'
import { useState } from 'react'
import { label, showValue } from '@/lib/format'
import { api } from '@/lib/http'
import { parse, useDataProfiles, useLinkTypes, useObjectTypes } from '@/lib/schema'
import type { DataProfile, DataRules, Level, LinkType, ObjectType, RowRule, TypeRule, Visibility } from '@/lib/types'
import { Badge, Button, Card, Dialog, Empty, ErrorBox, Field, Input, Loaded, Page, Select, Table } from '@/ui'
import { ObjectPicker } from '@/ui/ObjectPicker'

const IDENTIFYING: Record<Visibility, string> = { VISIBLE: 'visible', PSEUDONYM: 'as a pseudonym', HIDDEN: 'hidden' }
const LEVELS: Record<Level, string> = { NONE: 'not visible', READ: 'read only', WRITE: 'read and change' }
const NEW: DataRules = { identifying: 'VISIBLE', clinical: 'VISIBLE', otherTypes: 'WRITE', types: {}, purpose: null, export: false, emergency: false }
const EXCEPTION: TypeRule = { level: null, identifying: null, clinical: null, rows: null }

export default function DataProfiles() {
  const queries = useQueryClient()
  const profiles = useDataProfiles(true)
  const [open, setOpen] = useState<DataProfile['profile'] | 'new' | null>(null)
  const refresh = { onSettled: () => queries.invalidateQueries({ queryKey: ['data-profiles'] }) }
  const setDefault = useMutation({ mutationFn: (profileId: string | null) => api('/api/v1/settings/default-data-profile', { method: 'PUT', body: { profileId } }), ...refresh })
  const remove = useMutation({ mutationFn: (id: string) => api(`/api/v1/data-profiles/${id}`, { method: 'DELETE' }), ...refresh })
  return (
    <Page title="Data profiles" description="Which data somebody sees and changes, whatever the role allows to do with it. Assign them to members and API keys; everybody else has the default."
      actions={<Button kind="primary" onClick={() => setOpen('new')}>New profile</Button>}>
      <ErrorBox error={setDefault.error ?? remove.error} />
      <Card padded={false}><Loaded query={profiles}>{list => list.length === 0 ? <Empty>There are no profiles. Everybody sees all data that the role allows.</Empty> : <Table head={['Profile', 'Names and addresses', 'Clinical data', 'Assigned to', '']}>{list.map(({ profile: p, isDefault, users, apiKeys }) => (
        <tr key={p.id}><td><button type="button" className="cursor-pointer text-blue-300 hover:underline" onClick={() => setOpen(p)}>{p.name}</button> {isDefault && <Badge tone="info">default</Badge>}{p.description && <p className="text-xs text-on-surface-dim">{p.description}</p>}</td>
          <td>{IDENTIFYING[p.rules.identifying]}</td><td>{IDENTIFYING[p.rules.clinical]}</td><td>{users.length} members, {apiKeys.length} API keys</td>
          <td className="whitespace-nowrap text-right"><Button kind="ghost" disabled={setDefault.isPending} onClick={() => setDefault.mutate(isDefault ? null : p.id)}>{isDefault ? 'No default' : 'Make default'}</Button>
            <Button kind="ghost" disabled={remove.isPending} onClick={() => { if (confirm(`Delete ${p.name}?`)) remove.mutate(p.id) }}>Delete</Button></td></tr>))}</Table>}</Loaded></Card>
      {open && <Edit profile={open === 'new' ? null : open} onClose={() => setOpen(null)} />}
    </Page>
  )
}

function Edit({ profile, onClose }: { profile: DataProfile['profile'] | null; onClose: () => void }) {
  const queries = useQueryClient()
  const types = useObjectTypes(), links = useLinkTypes()
  const [rules, setRules] = useState(profile?.rules ?? NEW)
  const change = (part: Partial<DataRules>) => setRules({ ...rules, ...part })
  const exception = (type: string, part: Partial<TypeRule> | null) => {
    const { [type]: before, ...others } = rules.types
    change({ types: part ? { ...others, [type]: { ...EXCEPTION, ...before, ...part } } : others })
  }
  const save = useMutation({
    mutationFn: (f: FormData) => api(`/api/v1/data-profiles${profile ? `/${profile.id}` : ''}`, { method: profile ? 'PUT' : 'POST', body: { name: f.get('name'), description: f.get('description') || null, rules: { ...rules, purpose: f.get('purpose') || null } } }),
    onSuccess: () => { queries.invalidateQueries(); onClose() },
  })
  const without = (types.data ?? []).filter(t => !(t.apiName in rules.types))
  return (
    <Dialog title={profile?.name ?? 'New profile'} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" type="submit" form="profile" disabled={save.isPending}>Save</Button></>}>
      <form id="profile" className="space-y-4" onSubmit={e => { e.preventDefault(); save.mutate(new FormData(e.currentTarget)) }}>
        <Field label="Name"><Input name="name" required maxLength={100} defaultValue={profile?.name} /></Field>
        <Field label="Description"><Input name="description" maxLength={2000} defaultValue={profile?.description ?? ''} /></Field>
        <div className="grid gap-4 sm:grid-cols-3">
          <Field label="Data that names people"><Select value={rules.identifying} onChange={e => change({ identifying: e.target.value as Visibility })}>{Object.entries(IDENTIFYING).map(([v, name]) => <option key={v} value={v}>{name}</option>)}</Select></Field>
          <Field label="Clinical data"><Select value={rules.clinical} onChange={e => change({ clinical: e.target.value as Visibility })}><option value="VISIBLE">visible</option><option value="HIDDEN">hidden</option></Select></Field>
          <Field label="All objects"><Select value={rules.otherTypes} onChange={e => change({ otherTypes: e.target.value as Level })}>{Object.entries(LEVELS).map(([v, name]) => <option key={v} value={v}>{name}</option>)}</Select></Field>
        </div>
        <Field label="Purpose" hint="Is in every entry of the access log, such as the number of a study"><Input name="purpose" maxLength={200} defaultValue={rules.purpose ?? ''} /></Field>
        <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={rules.export} onChange={e => change({ export: e.target.checked })} />May export the data that is visible</label>
        <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={rules.emergency} onChange={e => change({ emergency: e.target.checked })} />May lift the restrictions in an emergency, for up to 4 hours and with a reason that the owners are told</label>
      </form>
      <h3 className="pt-2 font-display text-sm font-semibold">Exceptions</h3>
      {Object.entries(rules.types).map(([name, rule]) => {
        const type = types.data?.find(t => t.apiName === name)
        return type && <Exception key={name} type={type} types={types.data!} links={links.data ?? []} rule={rule} onChange={part => exception(name, part)} />
      })}
      <Field label="Add an exception for"><Select value="" onChange={e => exception(e.target.value, {})}><option value="" disabled>choose a type</option>{without.map(t => <option key={t.id} value={t.apiName}>{t.displayName}</option>)}</Select></Field>
      <ErrorBox error={save.error} />
    </Dialog>
  )
}

function Exception({ type, types, links, rule, onChange }: { type: ObjectType; types: ObjectType[]; links: LinkType[]; rule: TypeRule; onChange: (part: Partial<TypeRule> | null) => void }) {
  const general = <option value="">as in general</option>
  return (
    <section aria-label={type.displayName} className="space-y-3 rounded-lg border border-outline-variant/40 p-4">
      <div className="flex items-center justify-between"><h4 className="text-sm font-medium">{type.displayName}</h4><button type="button" aria-label={`Remove the exception for ${type.displayName}`} className="cursor-pointer text-on-surface-dim hover:text-error" onClick={() => onChange(null)}><X size={16} /></button></div>
      <div className="grid gap-3 sm:grid-cols-3">
        <Field label="Objects"><Select value={rule.level ?? ''} onChange={e => onChange({ level: e.target.value as Level || null })}>{general}{Object.entries(LEVELS).map(([v, name]) => <option key={v} value={v}>{name}</option>)}</Select></Field>
        <Field label="Names people"><Select value={rule.identifying ?? ''} onChange={e => onChange({ identifying: e.target.value as Visibility || null })}>{general}{Object.entries(IDENTIFYING).map(([v, name]) => <option key={v} value={v}>{name}</option>)}</Select></Field>
        <Field label="Clinical data"><Select value={rule.clinical ?? ''} onChange={e => onChange({ clinical: e.target.value as Visibility || null })}>{general}<option value="VISIBLE">visible</option><option value="HIDDEN">hidden</option></Select></Field>
      </div>
      <Rows type={type} types={types} links={links} rows={rule.rows} onChange={rows => onChange({ rows })} />
    </section>
  )
}

/** Restricts a type to some of its objects. Kept here until it is complete. */
function Rows({ type, types, links, rows, onChange }: { type: ObjectType; types: ObjectType[]; links: LinkType[]; rows: RowRule | null; onChange: (rows: RowRule | null) => void }) {
  const [kind, setKind] = useState(rows ? rows.property ? 'property' : 'path' : '')
  const [path, setPath] = useState(rows?.path ?? [])
  const [names, setNames] = useState<Record<string, string>>({})
  const reached: ObjectType[] = [type]
  path.forEach((step, i) => {
    const link = links.find(l => l.apiName === step), id = link && (link.sourceObjectTypeId === reached[i]?.id ? link.targetObjectTypeId : link.sourceObjectTypeId)
    reached.push(types.find(t => t.id === id)!)
  })
  const target = reached.at(-1), next = links.filter(l => target && [l.sourceObjectTypeId, l.targetObjectTypeId].includes(target.id))
  const lead = (p: string[]) => { setPath(p); onChange(null) }
  const objects = rows?.objects ?? []
  const pick = (ids: string[]) => onChange(ids.length ? { path, objects: ids, property: null, values: [] } : null)
  const usable = type.properties.filter(p => p.sensitivity !== 'IDENTIFYING')
  const property = usable.find(p => p.apiName === rows?.property)
  return (
    <div className="space-y-3">
      <Field label="Only some of them"><Select value={kind} onChange={e => { setKind(e.target.value); setPath([]); onChange(null) }}><option value="">all</option><option value="path">those that are linked to certain objects</option><option value="property">those with certain values</option></Select></Field>
      {kind === 'path' && <>
        <div className="flex flex-wrap items-center gap-2 text-sm">{path.map((step, i) => <Badge key={i}>{links.find(l => l.apiName === step)?.displayName ?? step} → {reached[i + 1]?.displayName}</Badge>)}
          {path.length > 0 && <Button kind="ghost" onClick={() => lead(path.slice(0, -1))}>Remove the last link</Button>}
          {path.length < 4 && next.length > 0 && <Select aria-label="Next link" className="w-56" value="" onChange={e => lead([...path, e.target.value])}><option value="" disabled>{path.length ? 'and from there over' : 'linked over'}</option>{next.map(l => <option key={l.id} value={l.apiName}>{l.displayName}</option>)}</Select>}</div>
        {path.length > 0 && <><ObjectPicker key={path.join()} type={target} onPick={o => { setNames({ ...names, [o.id]: label(o) }); if (!objects.includes(o.id)) pick([...objects, o.id]) }} />
          <div className="flex flex-wrap gap-2">{objects.map(id => <Button key={id} kind="ghost" aria-label={`Remove ${names[id] ?? id}`} onClick={() => pick(objects.filter(o => o !== id))}>{names[id] ?? id.slice(0, 8)}<X size={14} /></Button>)}</div></>}
      </>}
      {kind === 'property' && <div className="grid gap-3 sm:grid-cols-2">
        <Field label="Property"><Select value={rows?.property ?? ''} onChange={e => onChange({ path: [], objects: [], property: e.target.value, values: [] })}><option value="" disabled>choose</option>{usable.map(p => <option key={p.id} value={p.apiName}>{p.displayName}</option>)}</Select></Field>
        {property && <Field label="Values, separated by commas"><Input defaultValue={rows!.values.map(showValue).join(', ')} onBlur={e => onChange({ ...rows!, values: e.target.value.split(',').map(v => v.trim()).filter(Boolean).map(v => parse(property.dataType, v)) })} /></Field>}
      </div>}
    </div>
  )
}
