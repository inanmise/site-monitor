import { useEffect, useMemo, useRef, useState } from 'react'
import { ListPlus } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { useNocSaveConfirm } from '../../noc/forms/useNocSaveConfirm.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Progress } from '@/components/shadcn/progress'
import { cn } from '@/lib/utils'
import { addOutcome, inventoryBody } from './pqcBulkModel.js'
import { usePermissions } from '../../../contexts/PermissionsProvider.jsx'
import { mergeWriteTeams } from '../../../hooks/useMonitorTeamPick.js'

const OUTCOME_TONE = {
  done: 'border-success/40 bg-success/10 text-success',
  exists: 'border-border bg-muted text-muted-foreground',
  skipped: 'border-border bg-muted text-muted-foreground',
  unknown: 'border-warning/40 bg-warning/10 text-warning',
  denied: 'border-destructive/40 bg-destructive/10 text-destructive',
  invalid: 'border-destructive/40 bg-destructive/10 text-destructive',
  failed: 'border-destructive/40 bg-destructive/10 text-destructive',
}

/**
 * Takım listelerini kimliğe göre birleştir (önce yazılabilir takımlar). `grant: true` (takım yalnız erişim paylaşımıyla
 * yazılabilir) KORUNUR — aynı takım iki listede varsa ve birinde paylaşım işareti yoksa kendi kapsamı kazanır (ilk görülen).
 */
export function mergeTeams(a, b) {
  const out = []
  const seen = new Set()
  for (const tm of [...(a || []), ...(b || [])]) {
    if (!tm || tm.id == null || seen.has(String(tm.id))) continue
    seen.add(String(tm.id))
    const row = { id: tm.id, name: tm.name || tm.team_name || String(tm.id) }
    if (tm.grant === true) row.grant = true
    out.push(row)
  }
  return out.sort((x, y) => String(x.name).localeCompare(String(y.name), 'tr'))
}

/**
 * Yönetici takım listesinden (`/admin/teams`, GÖRÜŞ kapsamıyla süzülür — yazılamayan takım içerebilir) yalnız YAZILABİLİR
 * olanları seçer: genel yönetici hepsini, kapsamlı yönetici yalnız `manage_team_ids` içindekileri. Kapsam bilinmiyorsa
 * (izin anlık görüntüsü yok / eski sunucu) hiçbiri — yalnız `writeTeams` (üyelik + paylaşım) kalır.
 */
export function writableAdminTeams(adminTeams, scope) {
  const list = Array.isArray(adminTeams) ? adminTeams : []
  if (scope?.global_admin === true) return list
  const ids = Array.isArray(scope?.manage_team_ids) ? new Set(scope.manage_team_ids.map(String)) : null
  if (!ids) return []
  return list.filter((tm) => tm && ids.has(String(tm.id)))
}

/**
 * Toplu tarama sonuçlarından envantere ekleme (paket B). MEVCUT envanter ekleme yolu (`POST /api/admin/inventory`) —
 * aynı izin / kapsam kuralları, sunucu karar verir. 7/24 onayı BİR kez sorulur; kayıtlar sırayla eklenir, her satırın
 * sonucu ayrı yazılır (sessiz düşme yok). Yanıtsız istek "sonuç bilinmiyor" — kör tekrar yok.
 */
export default function PqcAddInventoryDialog({ rows, writeTeams, onClose }) {
  const t = useT()
  const nocConfirm = useNocSaveConfirm()
  const [teams, setTeams] = useState(() => mergeTeams(writeTeams, []))
  const [teamId, setTeamId] = useState(() => (writeTeams?.length === 1 ? String(writeTeams[0].id) : ''))
  const [useProxy, setUseProxy] = useState(false)
  const [phase, setPhase] = useState('pick')   // pick | running | done
  const [results, setResults] = useState({})
  const stopRef = useRef(false)
  const aliveRef = useRef(true)

  const { scope } = usePermissions()
  const scopeRef = useRef(scope)
  scopeRef.current = scope

  useEffect(() => {
    aliveRef.current = true
    let off = false
    // Yönetici rollerinde kapsamla süzülmüş takım listesi okunur; yalnız YAZILABİLİR olanlar eklenir (genel yönetici: hepsi,
    // kapsamlı yönetici: yönettikleri). Paylaşımla yazılan takımın `grant` işareti korunur (flagExisting). Okunamazsa yalnız
    // yazılabilir takımlar (üyelik + paylaşım) kalır.
    api.admin.getTeams().then((res) => {
      if (off || !res?.success || !Array.isArray(res.data)) return
      const admin = writableAdminTeams(res.data, scopeRef.current)
      if (!admin.length) return
      setTeams((prev) => mergeTeams(mergeWriteTeams(admin, prev, { flagExisting: true }), []))
    }).catch(() => {})
    return () => { off = true; aliveRef.current = false; stopRef.current = true }
  }, [])

  const chosen = teams.find((tm) => String(tm.id) === teamId) || null
  // Yalnız paylaşımla yazılan takımda 7/24 yönlendirmesi paylaşılmaz: soru sorulmaz (kilitli), istek 7/24 göndermez.
  const grantOnly = chosen?.grant === true

  const doneIdx = useMemo(() => Object.entries(results).filter(([, v]) => v.outcome === 'done').map(([k]) => Number(k)), [results])
  const counts = useMemo(() => {
    const c = {}
    for (const v of Object.values(results)) c[v.outcome] = (c[v.outcome] || 0) + 1
    return c
  }, [results])

  const run = async () => {
    if (!teamId || phase !== 'pick') return
    const noc = await nocConfirm.ask({ type: 'SSL', monitorId: null, nocNotify: false, locked: grantOnly })
    if (!noc || !aliveRef.current) return
    setPhase('running')
    stopRef.current = false
    for (const r of rows) {
      if (!aliveRef.current) return
      if (stopRef.current) {
        setResults((prev) => ({ ...prev, [r.i]: { outcome: 'skipped' } }))
        continue
      }
      let res
      try {
        res = await api.admin.addInventory(inventoryBody(r, { teamId: Number(teamId), nocNotify: grantOnly ? false : noc.nocNotify, useProxy }))
      } catch { res = null }
      if (!aliveRef.current) return
      const outcome = addOutcome(res)
      if (outcome === 'done') noc.done(res?.data?.id)
      setResults((prev) => ({ ...prev, [r.i]: { outcome, message: outcome === 'done' ? null : (res?.error || res?.message || null) } }))
    }
    if (aliveRef.current) setPhase('done')
  }

  const close = () => onClose?.(doneIdx)
  const finished = Object.keys(results).length
  const footer = phase === 'pick' ? (
    <>
      <Button variant="outline" onClick={close} data-slot="pqb-add-cancel">{t('pqb.add.cancel')}</Button>
      <Button onClick={run} disabled={!teamId} data-slot="pqb-add-run"><ListPlus aria-hidden="true" />{t('pqb.add.run', rows.length)}</Button>
    </>
  ) : phase === 'running' ? (
    <Button variant="outline" onClick={() => { stopRef.current = true }} data-slot="pqb-add-stop">{t('pqb.add.stop')}</Button>
  ) : (
    <Button onClick={close} data-slot="pqb-add-close">{t('pqb.add.close')}</Button>
  )

  return (
    <ModalShell open onClose={phase === 'running' ? () => { stopRef.current = true } : close}
      title={t('pqb.add.title', rows.length)} icon={ListPlus} size="lg" scrollBody busy={phase === 'running'}
      dismissOnBackdrop={phase !== 'running'} footer={footer}>
      <div className="flex flex-col gap-3" data-slot="pqb-add" data-phase={phase}>
        {phase === 'pick' && (
          <>
            <p className="m-0 text-sm text-muted-foreground">{t('pqb.add.desc')}</p>
            <div className="flex flex-col gap-1">
              <Label htmlFor="pqb-add-team">{t('pqb.add.team')}</Label>
              {teams.length === 0 ? (
                <p className="m-0 text-sm text-warning" data-slot="pqb-add-no-team">{t('pqb.add.noTeam')}</p>
              ) : (
                <NativeSelect id="pqb-add-team" value={teamId} onChange={(e) => setTeamId(e.target.value)} data-slot="pqb-add-team">
                  <NativeSelectOption value="">{t('pqb.add.pickTeam')}</NativeSelectOption>
                  {teams.map((tm) => <NativeSelectOption key={tm.id} value={String(tm.id)}>{tm.name}</NativeSelectOption>)}
                </NativeSelect>
              )}
            </div>
            {grantOnly && (
              <p className="m-0 text-sm text-muted-foreground" data-slot="pqb-add-grant-note">{t('pqb.add.grantNote')}</p>
            )}
            <Label className="flex min-h-10 w-fit cursor-pointer items-center gap-2 text-sm font-normal">
              <Checkbox checked={useProxy} onCheckedChange={(v) => setUseProxy(v === true)} data-slot="pqb-add-proxy" />
              {t('pqb.add.useProxy')}
            </Label>
          </>
        )}
        {phase !== 'pick' && (
          <div className="flex flex-col gap-1" aria-live="polite" data-slot="pqb-add-progress">
            <Progress value={rows.length ? Math.floor((finished / rows.length) * 100) : 0}
              aria-label={t('pqb.add.progress', finished, rows.length)} />
            <p className="m-0 text-sm">{t('pqb.add.progress', finished, rows.length)}</p>
            {phase === 'done' && (
              <p className="m-0 text-sm font-medium" data-slot="pqb-add-summary">
                {t('pqb.add.summary', counts.done || 0, counts.exists || 0,
                  (counts.denied || 0) + (counts.invalid || 0) + (counts.failed || 0), counts.unknown || 0, counts.skipped || 0)}
              </p>
            )}
            {counts.unknown > 0 && <p className="m-0 text-sm text-warning" data-slot="pqb-add-unsure">{t('pqb.add.unsure')}</p>}
          </div>
        )}
        <ul className="m-0 flex list-none flex-col gap-1 p-0" data-slot="pqb-add-rows">
          {rows.map((r) => {
            const res = results[r.i]
            return (
              <li key={r.i} data-slot="pqb-add-row" data-outcome={res?.outcome || 'pending'}
                className="flex min-w-0 flex-wrap items-center gap-2 rounded-md border px-2 py-1.5 text-sm">
                <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">{r.host}{Number(r.port) !== 443 ? `:${r.port}` : ''}</span>
                {res && (
                  <Badge variant="outline" className={cn('rounded-md whitespace-normal', OUTCOME_TONE[res.outcome])}>
                    {t(`pqb.add.out.${res.outcome}`)}
                  </Badge>
                )}
                {res?.message && <span className="w-full text-xs text-muted-foreground [overflow-wrap:anywhere]">{res.message}</span>}
              </li>
            )
          })}
        </ul>
        {nocConfirm.dialog}
      </div>
    </ModalShell>
  )
}
