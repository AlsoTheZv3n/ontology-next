import { useMutation, useQueryClient } from '@tanstack/react-query'
import { api } from '@/lib/http'
import { useDataProfiles } from '@/lib/schema'
import { useSession } from '@/lib/session'
import { ErrorBox, Select } from '@/ui'

/** Which data a member or an API key sees. */
export function ProfileSelect({ of, id, name }: { of: 'users' | 'api-keys'; id: string; name: string }) {
  const queries = useQueryClient()
  const { can } = useSession()
  const profiles = useDataProfiles(can('users:manage'))
  const assign = useMutation({ mutationFn: (profileId: string | null) => api(`/api/v1/${of}/${id}/data-profile`, { method: 'PUT', body: { profileId } }), onSettled: () => queries.invalidateQueries({ queryKey: ['data-profiles'] }) })
  const list = profiles.data ?? [], standard = list.find(p => p.isDefault)
  const own = list.find(p => (of === 'users' ? p.users : p.apiKeys).includes(id))
  return <>
    <Select aria-label={`Data that ${name} sees`} className="w-44" value={own?.profile.id ?? ''} disabled={!can('privacy:manage') || assign.isPending} onChange={e => assign.mutate(e.target.value || null)}>
      <option value="">{standard ? `default (${standard.profile.name})` : 'everything'}</option>{list.map(({ profile: p }) => <option key={p.id} value={p.id}>{p.name}</option>)}</Select>
    <ErrorBox error={assign.error} />
  </>
}
