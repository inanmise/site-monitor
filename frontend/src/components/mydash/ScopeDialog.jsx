import { useId, useMemo, useState } from 'react'
import { Filter } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import MultiTeamSelect from '../ui/MultiTeamSelect.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Button } from '@/components/shadcn/button'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { SCOPE_MAX_TEAMS, normalizeScope, scopeCaps } from './myDashModel.js'
import { scopeTypeLabel, scopeTypeOptions } from './scopeLabels.js'

/**
 * Kutu kapsamı penceresi (R3 öneri 9, 2026-12-10): kutuyu seçili takımlara (en çok {@link SCOPE_MAX_TEAMS}) ve — kutu
 * destekliyorsa — izleme türlerine daraltır. Hiçbiri seçilmezse kutu bütün görüş kapsamını gösterir. Aynı tür aynı kapsamla
 * ikinci kez eklenemez: `onSubmit` false dönerse pencere açık kalır ve nedeni söyler.
 *
 * `teamOptions` = [{value, label}] (görüş kapsamındaki takımlar); `loading` takım listesi okunuyor; `failed` okunamadı.
 */
export default function ScopeDialog({ type, title, initial, mode = 'edit', teamOptions = [], teamsLoading = false, teamsFailed = false,
  onRetryTeams, onSubmit, onClose }) {
  const t = useT()
  const caps = scopeCaps(type) || { teams: true, types: false }
  const typesLabelId = useId()
  const teamLabelId = useId()
  const [teams, setTeams] = useState(() => (initial?.team_ids || []).map(Number))
  const [types, setTypes] = useState(() => initial?.types || [])
  const [error, setError] = useState('')
  const typeOptions = useMemo(() => scopeTypeOptions(type), [type])
  // Kayıtlı ama listede olmayan takım (görüş kapsamından çıkmış / silinmiş) — seçili kalır, adı bilinmiyor diye yazılır
  const options = useMemo(() => {
    const known = new Set(teamOptions.map((o) => Number(o.value)))
    const extra = teams.filter((id) => !known.has(id)).map((id) => ({ value: id, label: t('mydash.wscope.teamUnnamed') }))
    return [...teamOptions, ...extra]
  }, [teamOptions, teams, t])
  const tooMany = teams.length > SCOPE_MAX_TEAMS
  const scope = normalizeScope({ team_ids: caps.teams ? teams : [], types: caps.types ? types : [] })
  const addMode = mode === 'add'
  const needScope = addMode && !scope

  const submit = () => {
    if (tooMany) { setError(t('mydash.wscope.tooMany', SCOPE_MAX_TEAMS)); return }
    if (needScope) { setError(t('mydash.wscope.needOne')); return }
    const ok = onSubmit(scope)
    if (ok === false) setError(t('mydash.wscope.duplicate'))
  }

  return (
    <ModalShell open onClose={onClose} title={t(addMode ? 'mydash.wscope.addTitle' : 'mydash.wscope.title', title)} icon={Filter} size="md" scrollBody
      footer={(
        <>
          <Button type="button" variant="outline" onClick={onClose}>{t('dlg.cancel')}</Button>
          {!addMode && (initial?.team_ids?.length || initial?.types?.length) ? (
            <Button type="button" variant="outline" onClick={() => { setTeams([]); setTypes([]); setError('') }} data-slot="mydash-scope-clear">
              {t('mydash.wscope.clear')}
            </Button>
          ) : null}
          <Button type="button" onClick={submit} data-slot="mydash-scope-save">{t(addMode ? 'mydash.wscope.addSave' : 'mydash.wscope.save')}</Button>
        </>
      )}>
      <div className="flex min-w-0 flex-col gap-4" data-slot="mydash-scope-dialog" data-type={type}>
        <p className="m-0 text-sm text-muted-foreground">{t(addMode ? 'mydash.wscope.addIntro' : 'mydash.wscope.intro')}</p>
        {caps.teams && (
          <div className="flex min-w-0 flex-col gap-1.5" data-field="team_ids">
            <p id={teamLabelId} className="m-0 text-sm font-semibold">{t('mydash.wscope.teams')}</p>
            {teamsFailed ? (
              <AlertBanner tone="warning" className="mb-0"
                actions={onRetryTeams ? <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={onRetryTeams}>{t('hist.retry')}</Button> : null}>
                {t('mydash.wscope.teamsFailed')}
              </AlertBanner>
            ) : (
              <MultiTeamSelect value={teams} onChange={(v) => { setTeams(v.map(Number)); setError('') }} options={options} wrap
                disabled={teamsLoading} placeholder={teamsLoading ? t('mydash.wscope.teamsLoading') : t('mydash.wscope.allTeams')}
                ariaLabelledBy={teamLabelId} />
            )}
            <p className={tooMany ? 'm-0 text-xs text-destructive' : 'm-0 text-xs text-muted-foreground'} data-slot="mydash-scope-teams-hint">
              {tooMany ? t('mydash.wscope.tooMany', SCOPE_MAX_TEAMS) : t('mydash.wscope.teamsHint', SCOPE_MAX_TEAMS)}
            </p>
          </div>
        )}
        {caps.types && (
          <div className="flex min-w-0 flex-col gap-1.5" data-field="types">
            <p id={typesLabelId} className="m-0 text-sm font-semibold">{t('mydash.wscope.types')}</p>
            <ToggleGroup type="multiple" variant="outline" spacing={1} value={types} aria-labelledby={typesLabelId}
              onValueChange={(v) => { setTypes(typeOptions.filter((k) => v.includes(k))); setError('') }}
              data-slot="mydash-scope-types" className="w-full flex-wrap justify-start">
              {typeOptions.map((k) => (
                <ToggleGroupItem key={k} value={k} data-type={k}
                  className="h-auto min-h-9 px-3 py-1.5 text-xs whitespace-normal pointer-coarse:min-h-10 data-[state=on]:border-primary data-[state=on]:bg-primary/10 data-[state=on]:text-primary">
                  {scopeTypeLabel(t, k)}
                </ToggleGroupItem>
              ))}
            </ToggleGroup>
            <p className="m-0 text-xs text-muted-foreground">{t('mydash.wscope.typesHint')}</p>
          </div>
        )}
        {!caps.types && <p className="m-0 text-xs text-muted-foreground" data-slot="mydash-scope-teams-only">{t('mydash.wscope.teamsOnly')}</p>}
        {caps.server && <p className="m-0 text-xs text-muted-foreground">{t('mydash.wscope.serverNote')}</p>}
        {error && <p role="alert" className="m-0 text-sm text-destructive" data-slot="mydash-scope-error">{error}</p>}
      </div>
    </ModalShell>
  )
}
