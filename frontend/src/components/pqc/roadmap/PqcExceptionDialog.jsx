import { useCallback, useEffect, useRef, useState } from 'react'
import { ShieldAlert, Trash2 } from 'lucide-react'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import { isUnsureResult } from '../../../utils/unsureResult.js'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Textarea } from '@/components/shadcn/textarea'
import { memberOptions, payloadOf } from '../../admin/forwards/alertForwardModel.js'
import { PQC_EXCEPTION_MAX_YEARS, PQC_EXCEPTION_REASON_MAX, addYears, exceptionBody, exceptionForm, exceptionProblems } from './pqcRoadmapModel.js'
import { fmtDay } from './roadmapFormat.js'

const FIELDS = ['reason', 'owner_user_id', 'end_date', 'version']

function FieldError({ id, error }) {
  if (!error) return null
  return <p id={id} role="alert" className="m-0 text-sm text-destructive [overflow-wrap:anywhere]">{error}</p>
}

/** Sunucunun ya da istemcinin alan kodu → metin (`pqx.v.<alan>.<kod>`; kod yoksa sunucu metni). */
function problemText(t, field, code) {
  if (field === 'reason' && code === 'tooLong') return t('pqx.v.reason.tooLong', PQC_EXCEPTION_REASON_MAX)
  if (field === 'end_date' && code === 'tooFar') return t('pqx.v.end_date.tooFar', PQC_EXCEPTION_MAX_YEARS)
  return t(`pqx.v.${field}.${code}`)
}

/**
 * Kayıt defterinden bir istisnayı yeniden okur → `{ state, item }`: `found` (item), `gone` (liste tam ve kayıt yok),
 * `truncated` (liste {@code LIST_MAX} kayıtta kesildi ve kayıt ilk kısımda yok — silinmiş DENEMEZ, bilinmiyor),
 * `failed` (okunamadı). Tek kayıt ucu yok; liste ucu kullanılır (K-D inceleme).
 */
export async function readException(inventoryId) {
  let res
  try { res = await api.pqc.exceptions({ scope: 'all' }) } catch { return { state: 'failed', item: null } }
  if (!res?.success) return { state: 'failed', item: null }
  const items = Array.isArray(res.data?.items) ? res.data.items : []
  const item = items.find((i) => String(i?.inventory_id) === String(inventoryId)) || null
  if (item) return { state: 'found', item }
  return { state: res.data?.truncated === true ? 'truncated' : 'gone', item: null }
}

/**
 * Kuantum geçişi paket K-D — risk kabulü / istisna formu (2026-12-24). `target` = `{ item }` (kayıt defterinden mevcut
 * istisna) ya da `{ domain, teamId, teamName, level }` (eylem listesinden yeni kayıt — satırlar envanter kimliği taşımaz,
 * sunucu alan adından bulur). Sorumlu kaydın takımının ETKİN üyeleri arasından seçilir (takımsız kayıtta etkin kullanıcı
 * dizini); kayıtlı sorumlu pasif / silinmişse seçimde "pasif" / "silinmiş" olarak kalır. Bitiş günü bugün … bugün + 2 yıl.
 * Düzenlemede yalnız değişen alanlar + okunan `version` gider; 409 eşzamanlı değişiklikte kim / ne zaman bandı.
 *
 * <p>Test kancaları: `pqx-dialog` (+ `data-mode` new | edit), `pqx-reason`, `pqx-owner`, `pqx-end`, `pqx-conflict`,
 * `pqx-exists`, `pqx-save`, `pqx-delete`, `pqx-owner-retry`.
 */
export default function PqcExceptionDialog({ target, today, onClose, onSaved }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const [base, setBase] = useState(target?.item || null)
  const [form, setForm] = useState(() => exceptionForm(target?.item || null))
  const [errors, setErrors] = useState({})
  const [busy, setBusy] = useState(false)
  const [conflict, setConflict] = useState(null)
  const [existsNote, setExistsNote] = useState(false)
  const [owners, setOwners] = useState({ state: 'loading', list: [] })
  const alive = useRef(true)
  const seq = useRef(0)

  const domain = base?.domain || target?.domain || ''
  const teamId = base ? base.team_id : target?.teamId
  const teamName = base ? base.team_name : target?.teamName

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])

  const loadOwners = useCallback(async () => {
    const my = ++seq.current
    setOwners((o) => ({ state: 'loading', list: o.list }))
    let res
    try {
      res = teamId != null ? await api.teams.members(teamId) : await api.users.directory()
    } catch {
      res = { success: false }
    }
    if (!alive.current || my !== seq.current) return
    if (!res?.success) { setOwners({ state: 'failed', list: [] }); return }
    const raw = teamId != null ? payloadOf(res)?.members : (Array.isArray(res.data) ? res.data : [])
    setOwners({ state: 'ok', list: memberOptions(raw) })
  }, [teamId])

  useEffect(() => { loadOwners() }, [loadOwners])

  const set = (f) => (e) => {
    const v = e?.target ? e.target.value : e
    setForm((p) => ({ ...p, [f]: v }))
    setErrors((p) => (p[f] ? { ...p, [f]: null } : p))
  }

  const applyItem = (item) => {
    setBase(item)
    setForm(exceptionForm(item))
    setErrors({})
    setConflict(null)
  }

  const loadLatest = async () => {
    if (!base || busy) return
    setBusy(true)
    let fresh
    try {
      fresh = await readException(base.inventory_id)
    } catch {
      fresh = { state: 'failed', item: null }
    } finally {
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (fresh.state === 'found') { applyItem(fresh.item); return }
    if (fresh.state === 'gone') { toast.info(t('pqx.gone')); onSaved?.(); onClose(); return }
    toast.error(t(fresh.state === 'truncated' ? 'pqx.readTruncatedText' : 'pqx.readFailedText'))
  }

  async function save(e) {
    e?.preventDefault?.()
    if (busy || conflict) return
    const problems = exceptionProblems(form, base, today)
    if (Object.keys(problems).length) {
      const map = {}
      for (const [f, code] of Object.entries(problems)) map[f] = problemText(t, f, code)
      setErrors(map)
      return
    }
    const body = exceptionBody(form, base)
    if (!body) { toast.info(t('pqx.nothing')); onClose(); return }
    setBusy(true)
    let res
    try {
      res = base ? await api.pqc.exceptionSave(base.inventory_id, body) : await api.pqc.exceptionCreate({ domain, ...body })
    } catch {
      res = { success: false, status: 0 }
    } finally {
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (res?.success) {
      toast.success(t(base ? 'pqx.saved' : 'pqx.created', domain))
      onSaved?.()
      onClose()
      return
    }
    if (isUnsureResult(res)) { toast.error(t('pqx.unsure')); onSaved?.(); onClose(); return }
    if (res?.code === 'CONCURRENT_MODIFICATION') { setConflict({ by: res.updated_by || null, at: res.updated_at || null }); return }
    if (!base && res?.code === 'PQC_EXCEPTION_EXISTS') {
      setBusy(true)
      let found
      try {
        found = res.inventory_id != null ? await readException(res.inventory_id) : { state: 'failed', item: null }
      } catch {
        found = { state: 'failed', item: null }
      } finally {
        if (alive.current) setBusy(false)
      }
      if (!alive.current) return
      if (found.state === 'found') { applyItem(found.item); setExistsNote(true); return }
      toast.error(found.state === 'truncated' ? t('pqx.existsTruncatedText') : (res.error || t('pqx.existsText')))
      return
    }
    if (res?.code === 'PQC_EXCEPTION_TEAM_CHANGED') { toast.error(res.error || t('pqx.saveFailedText')); onSaved?.(); onClose(); return }
    if (res?.field && FIELDS.includes(res.field)) { setErrors({ [res.field]: res.error || t('pqx.saveFailedText') }); return }
    toast.error(res?.error || t('pqx.saveFailedText'))
  }

  async function remove() {
    if (!base || busy) return
    const yes = await showConfirm({
      title: t('pqx.delete.title'), message: t('pqx.delete.body', domain),
      confirmText: t('pqx.delete.confirm'), cancelText: t('pqx.cancel'), variant: 'danger',
    })
    if (!yes || !alive.current) return
    setBusy(true)
    let res
    try {
      res = await api.pqc.exceptionDelete(base.inventory_id, base.version)
    } catch {
      res = { success: false, status: 0 }
    } finally {
      if (alive.current) setBusy(false)
    }
    if (!alive.current) return
    if (res?.success) { toast.success(t('pqx.deleted', domain)); onSaved?.(); onClose(); return }
    if (isUnsureResult(res)) { toast.error(t('pqx.unsure')); onSaved?.(); onClose(); return }
    if (res?.code === 'CONCURRENT_MODIFICATION') { setConflict({ by: res.updated_by || null, at: res.updated_at || null }); return }
    toast.error(res?.error || t('pqx.deleteFailedText'))
  }

  const inputProps = (f) => ({
    id: `pqx-${f}`,
    value: form[f] ?? '',
    onChange: set(f),
    'aria-invalid': errors[f] ? true : undefined,
    'aria-describedby': [`pqx-${f}-hint`, errors[f] ? `pqx-${f}-err` : null].filter(Boolean).join(' '),
  })

  const maxDay = today ? addYears(today, PQC_EXCEPTION_MAX_YEARS) : undefined
  const reasonLen = Array.from(form.reason || '').length
  const ownerKnown = owners.list.some((o) => String(o.userId) === String(form.owner_user_id))
  const keepOwner = base && base.owner_user_id != null && String(form.owner_user_id) === String(base.owner_user_id) && !ownerKnown
  const keptLabel = keepOwner
    ? `${base.owner_name || t('pqx.f.ownerUnnamed')} (${t(base.owner_deleted ? 'pqx.f.ownerDeleted' : base.owner_active === false ? 'pqx.f.ownerInactive' : 'pqx.f.ownerOther')})`
    : null

  return (
    <ModalShell open onClose={onClose} busy={busy} size="md" scrollBody icon={ShieldAlert}
      title={t(base ? 'pqx.titleEdit' : 'pqx.titleNew', domain)}
      footer={(
        <>
          {base && base.can_edit !== false && (
            <Button type="button" variant="outline" data-slot="pqx-delete" onClick={remove} disabled={busy}
              className="me-auto text-destructive">
              <Trash2 aria-hidden="true" />{t('pqx.delete.button')}
            </Button>
          )}
          <Button type="button" variant="outline" onClick={onClose} disabled={busy}>{t('pqx.cancel')}</Button>
          <Button type="button" data-slot="pqx-save" onClick={save} disabled={busy || !!conflict} aria-busy={busy || undefined}>
            {t(base ? 'pqx.save' : 'pqx.create')}
          </Button>
        </>
      )}>
      <form data-slot="pqx-dialog" data-mode={base ? 'edit' : 'new'} onSubmit={save} noValidate className="grid gap-3">
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
          {t('pqx.intro')}
          {teamName ? <> {t('pqx.teamLine', teamName)}</> : null}
        </p>
        {existsNote && (
          <p data-slot="pqx-exists" role="status"
            className="m-0 rounded-md border border-primary/30 bg-primary/5 px-3 py-2 text-sm [overflow-wrap:anywhere]">
            {t('pqx.existsNote')}
          </p>
        )}
        {conflict && (
          <div data-slot="pqx-conflict" role="alert"
            className="flex flex-col gap-2 rounded-md border border-warning/40 bg-warning/10 px-3 py-2 text-sm">
            <span className="[overflow-wrap:anywhere]">
              {conflict.by ? t('pqx.conflictBy', conflict.by, conflict.at ? fmtDay(conflict.at, lang) : '—') : t('pqx.conflict')}
            </span>
            <Button type="button" variant="outline" size="sm" className="w-fit pointer-coarse:h-10" onClick={loadLatest} disabled={busy}>
              {t('pqx.loadLatest')}
            </Button>
          </div>
        )}
        <div className="flex min-w-0 flex-col gap-1" data-field="reason">
          <Label htmlFor="pqx-reason">{t('pqx.f.reason')}</Label>
          <Textarea {...inputProps('reason')} data-slot="pqx-reason" rows={4} placeholder={t('pqx.f.reasonPh')} />
          <p id="pqx-reason-hint" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqx.f.reasonHint', reasonLen, PQC_EXCEPTION_REASON_MAX)}
          </p>
          <FieldError id="pqx-reason-err" error={errors.reason} />
        </div>
        <div className="flex min-w-0 flex-col gap-1" data-field="owner_user_id">
          <Label htmlFor="pqx-owner_user_id">{t('pqx.f.owner')}</Label>
          <NativeSelect {...inputProps('owner_user_id')} data-slot="pqx-owner" className="w-full"
            disabled={owners.state === 'loading' && owners.list.length === 0}>
            <NativeSelectOption value="">{t(owners.state === 'loading' ? 'pqx.f.ownerLoading' : 'pqx.f.ownerPick')}</NativeSelectOption>
            {keepOwner && <NativeSelectOption value={String(base.owner_user_id)}>{keptLabel}</NativeSelectOption>}
            {owners.list.map((o) => (
              <NativeSelectOption key={String(o.userId)} value={String(o.userId)}>
                {o.username && o.username !== o.displayName ? `${o.displayName} (${o.username})` : o.displayName}
              </NativeSelectOption>
            ))}
          </NativeSelect>
          <p id="pqx-owner_user_id-hint" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t(teamId != null ? 'pqx.f.ownerHint' : 'pqx.f.ownerHintTeamless')}
          </p>
          {owners.state === 'failed' && (
            <div className="flex flex-wrap items-center gap-2 text-sm text-destructive">
              <span>{t('pqx.f.ownersFailedText')}</span>
              <Button type="button" variant="outline" size="sm" data-slot="pqx-owner-retry" className="pointer-coarse:h-10" onClick={loadOwners}>
                {t('pqx.retry')}
              </Button>
            </div>
          )}
          <FieldError id="pqx-owner_user_id-err" error={errors.owner_user_id} />
        </div>
        <div className="flex min-w-0 flex-col gap-1" data-field="end_date">
          <Label htmlFor="pqx-end_date">{t('pqx.f.end')}</Label>
          <Input {...inputProps('end_date')} data-slot="pqx-end" type="date" min={today || undefined} max={maxDay}
            className="w-full sm:w-56" />
          <p id="pqx-end_date-hint" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqx.f.endHint', PQC_EXCEPTION_MAX_YEARS)}
          </p>
          <FieldError id="pqx-end_date-err" error={errors.end_date} />
        </div>
        <FieldError id="pqx-version-err" error={errors.version} />
      </form>
    </ModalShell>
  )
}
