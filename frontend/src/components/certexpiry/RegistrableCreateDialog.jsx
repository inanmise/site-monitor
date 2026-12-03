import { useEffect, useRef, useState } from 'react'
import { CircleCheck, CircleX, Globe, Loader2, MinusCircle } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import Field from '../ui/Field.jsx'
import { useFormErrors } from '../../hooks/useFormErrors.js'
import { useNocSaveConfirm } from '../noc/forms/useNocSaveConfirm.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { cn } from '@/lib/utils'
import { DEFAULT_TAGS, createBody, defaultTeamOf, failureText, lockedTeam, teamNameOf } from './registrableCoverageModel.js'
import { isUnsureResult } from '../../utils/unsureResult.js'

/** `/monitoring/defaults` okumasının üst sınırı — gelmezse sunucu varsayılanlarıyla oluşturulur. */
const DEFAULTS_WAIT_MS = 4000

/**
 * Kayıt alanı için Alan Adı izlemesi oluşturma (2026-12-03, S1 madde 3) — tek satır ya da seçilen satırlar. Mevcut
 * `POST /api/monitoring/domain` ucunu TEK TEK çağırır (yetki, doğrulama, denetim, değişiklik geçmişi aynı); satır sonucu
 * listelenir, bir satırın hatası diğerlerini durdurmaz, "Durdur" kalanları atlar. Grup ve etiket oluşturma ucunun zorunlu
 * alanlarıdır (formdaki kural); takım tek satırda seçilebilir, toplu oluşturmada her satır kendi önerilen takımına gider.
 * Kayıtta 7/24 onayı (useNocSaveConfirm) bir kez sorulur.
 *
 * Test kancaları: `reg-create-dialog`, `reg-create-team`, `reg-create-group`, `reg-create-tags`, `reg-create-submit`,
 * `reg-create-stop`, `reg-create-result` (`data-registrable`, `data-state` done | failed | skipped | running | pending).
 */
export default function RegistrableCreateDialog({ items, onClose, onCreated }) {
  const t = useT()
  const single = items.length === 1 ? items[0] : null
  const [teamId, setTeamId] = useState(() => (single ? defaultTeamOf(single) : null))
  const [groupName, setGroupName] = useState(() => (single?.default_group || items.find((i) => i.default_group)?.default_group || ''))
  const [tags, setTags] = useState(DEFAULT_TAGS)
  const [phase, setPhase] = useState('form')   // form | running | done
  const [rows, setRows] = useState(() => items.map((i) => ({ item: i, state: 'pending', message: null })))
  const stopRef = useRef(false)
  const aliveRef = useRef(true)
  const fe = useFormErrors(items.map((i) => i.registrable).join('|'))
  const nocConfirm = useNocSaveConfirm()

  // Kurulumda İKİ bayrak da sıfırlanır: StrictMode (geliştirme) bağla → sök → bağla yapar; yalnız sökümde kalan
  // `stopRef = true` ilk gönderimde her satırı "durduruldu" diye atlatıyordu (e2e 2026-12-03).
  useEffect(() => {
    aliveRef.current = true
    stopRef.current = false
    return () => { aliveRef.current = false; stopRef.current = true }
  }, [])

  async function loadDefaults() {
    let timer = null
    try {
      const res = await Promise.race([
        api.monitoring.monitorDefaults?.(),
        new Promise((resolve) => { timer = setTimeout(() => resolve(null), DEFAULTS_WAIT_MS) }),
      ])
      return res?.success ? (res.data?.domain || null) : null
    } catch {
      return null
    } finally {
      clearTimeout(timer)
    }
  }

  async function submit() {
    if (phase !== 'form') return
    if (fe.check({
      group: !groupName.trim() && t('regcov.err.group'),
      tags: !tags.trim() && t('regcov.err.tags'),
      team: single && !teamId && t('regcov.err.team'),
    })) return
    // Yalnız erişim paylaşımıyla yazılan takımda 7/24 paylaşılmaz (sunucu 403): soru o zaman sorulmaz; karışık toplu
    // oluşturmada sorulur ama paylaşım takımı satırları 7/24'sız kaydedilir (S1 inceleme L8).
    const teamOfItem = (item) => (single ? teamId : defaultTeamOf(item))
    const allLocked = items.every((item) => lockedTeam(item, teamOfItem(item)))
    const noc = await nocConfirm.ask({ type: 'DOMAIN', monitorId: null, nocNotify: false, locked: allLocked })
    if (!noc || !aliveRef.current) return
    setPhase('running')
    const defaults = await loadDefaults()
    let created = 0, unsure = 0
    for (let i = 0; i < items.length; i++) {
      if (!aliveRef.current) return
      if (stopRef.current) {
        setRows((rs) => rs.map((r, k) => (k >= i && r.state === 'pending' ? { ...r, state: 'skipped' } : r)))
        break
      }
      const item = items[i]
      const team = teamOfItem(item)
      const locked = lockedTeam(item, team)
      setRows((rs) => rs.map((r, k) => (k === i ? { ...r, state: 'running' } : r)))
      let state = 'failed', message = null
      if (team == null) {
        message = t('regcov.res.noTeam')
      } else {
        try {
          const res = await api.monitoring.createDomainMonitor(createBody(item, { teamId: team, groupName, tags, nocNotify: noc.nocNotify && !locked, defaults }))
          if (res?.success) {
            state = 'done'
            created++
            if (noc.nocNotify && locked) message = t('regcov.res.nocShared')
            try { noc.done(res.data?.id) } catch { /* bilgi amaçlı */ }
          } else if (isUnsureResult(res)) {
            // Yanıt yok / ağ geçidi kesti: izleme oluşmuş olabilir — körlemesine tekrar denenmez, liste yeniden okunur
            message = t('regcov.res.unknown')
            unsure++
          } else {
            message = failureText(res, t('regcov.res.failed'))
          }
        } catch {
          message = t('regcov.res.unknown')
          unsure++
        }
      }
      if (!aliveRef.current) return
      setRows((rs) => rs.map((r, k) => (k === i ? { ...r, state, message } : r)))
    }
    if (!aliveRef.current) return
    setPhase('done')
    if (created > 0 || unsure > 0) onCreated?.()
  }

  const running = phase === 'running'
  const resultIcon = { done: CircleCheck, failed: CircleX, skipped: MinusCircle, running: Loader2, pending: null }
  const resultTone = { done: 'text-success', failed: 'text-destructive', skipped: 'text-muted-foreground', running: 'text-muted-foreground', pending: 'text-muted-foreground' }

  return (
    <ModalShell open onClose={() => { if (!running) onClose() }} size="md" icon={Globe} busy={running}
      dismissOnBackdrop={!running} dismissOnEscape={!running}
      title={single ? t('regcov.create.titleOne', single.registrable) : t('regcov.create.titleMany', items.length)}
      footer={(
        <div className="flex w-full flex-wrap items-center justify-end gap-2" data-slot="reg-create-footer">
          {phase === 'form' && (
            <>
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={onClose}>{t('app.cancel')}</Button>
              <Button type="button" data-slot="reg-create-submit" className="pointer-coarse:h-10" onClick={submit}>
                {single ? t('regcov.create.submitOne') : t('regcov.create.submitMany', items.length)}
              </Button>
            </>
          )}
          {running && (
            <Button type="button" variant="outline" data-slot="reg-create-stop" className="pointer-coarse:h-10" onClick={() => { stopRef.current = true }}>
              {t('regcov.create.stop')}
            </Button>
          )}
          {phase === 'done' && (
            <Button type="button" className="pointer-coarse:h-10" onClick={onClose}>{t('app.close')}</Button>
          )}
        </div>
      )}>
      <div data-slot="reg-create-dialog" data-phase={phase} className="flex min-w-0 flex-col gap-1">
        <p className="mb-3 text-sm text-muted-foreground">{t('regcov.create.desc')}</p>
        {phase === 'form' && (
          <>
            {single && (
              <Field label={t('regcov.create.team')} required {...fe.fieldProps('team')}
                hint={single.create_team_ids?.length > 1 ? t('regcov.create.teamHint') : undefined}>
                {({ id, describedBy, invalid }) => (
                  // Sarmalayıcı tam genişlik: uzun AD takım adı telefonda pencereyi taşırmasın
                  <div data-slot="reg-create-team" className="min-w-0 max-w-full [&_[data-slot=native-select-wrapper]]:w-full">
                  <NativeSelect id={id} aria-describedby={describedBy} aria-invalid={invalid}
                    className="pointer-coarse:min-h-10" value={teamId ?? ''}
                    onChange={(e) => { setTeamId(e.target.value ? Number(e.target.value) : null); fe.clear('team') }}>
                    {(single.create_team_ids || []).map((tid) => (
                      <NativeSelectOption key={tid} value={tid}>{teamNameOf(single, tid) || t('regcov.teamUnnamed')}</NativeSelectOption>
                    ))}
                  </NativeSelect>
                  </div>
                )}
              </Field>
            )}
            <Field label={t('regcov.create.group')} required {...fe.fieldProps('group')} hint={t('regcov.create.groupHint')}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} data-slot="reg-create-group" aria-describedby={describedBy} aria-invalid={invalid} maxLength={100}
                  value={groupName} onChange={(e) => { setGroupName(e.target.value); fe.clear('group') }} />
              )}
            </Field>
            <Field label={t('regcov.create.tags')} required {...fe.fieldProps('tags')} hint={t('regcov.create.tagsHint')}>
              {({ id, describedBy, invalid }) => (
                <Input id={id} data-slot="reg-create-tags" aria-describedby={describedBy} aria-invalid={invalid} maxLength={200}
                  value={tags} onChange={(e) => { setTags(e.target.value); fe.clear('tags') }} />
              )}
            </Field>
          </>
        )}
        {(!single || phase !== 'form') && (
          <ul data-slot="reg-create-results" className="m-0 flex list-none flex-col gap-1.5 p-0">
            {rows.map((r) => {
              const Icon = resultIcon[r.state]
              const team = single ? teamNameOf(r.item, teamId) : teamNameOf(r.item, defaultTeamOf(r.item))
              return (
                <li key={r.item.registrable} data-slot="reg-create-result" data-registrable={r.item.registrable} data-state={r.state}
                  className="flex min-w-0 items-start gap-2 rounded-md border px-2.5 py-2 text-sm">
                  <span className={cn('mt-0.5 size-4 shrink-0', resultTone[r.state])} aria-hidden="true">
                    {Icon && <Icon className={cn('size-4', r.state === 'running' && 'animate-spin motion-reduce:animate-none')} />}
                  </span>
                  <span className="min-w-0 flex-1">
                    <span className="block font-mono font-semibold [overflow-wrap:anywhere]">{r.item.registrable}</span>
                    <span className="block text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {t(`regcov.res.${r.state}`)}{team ? ` · ${team}` : ''}{r.message ? ` — ${r.message}` : ''}
                    </span>
                  </span>
                </li>
              )
            })}
          </ul>
        )}
        {nocConfirm.dialog}
      </div>
    </ModalShell>
  )
}
