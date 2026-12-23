import { useEffect, useRef, useState } from 'react'
import { ListPlus, RefreshCw, Trash2 } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { serverFieldErrors } from '../../utils/formErrors.js'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import AlertBanner from '../ui/AlertBanner.jsx'
import Field from '../ui/Field.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { useToast } from '../ui/Toast.jsx'
import ColorPicker from './ColorPicker.jsx'
import { DEFAULT_COLOR, DEFAULT_LIMITS, codeOf } from './reminderModel.js'

/**
 * Liste ekleme / düzenleme / silme penceresi (2026-12-11). Yeni listede sahiplik (kişisel / takım) ve takım seçilir;
 * düzenlemede yalnız ad + renk (değişen alanlar + `version`). Silme: hatırlatmalar SİLİNMEZ, "Listesiz"e düşer (sunucu
 * `{moved:n}` döner). Ad sahiplik içinde tekil (409 `REMINDER_LIST_NAME_TAKEN` → alanın altında).
 * 409 `CONCURRENT_MODIFICATION`: liste yeniden okunur ve yeni sürüm / ad / renk taban olur (kullanıcının bu pencerede
 * değiştirdiği ad / renk korunur, değiştirmediği taze değeri alır) — sonraki "Kaydet" eski sürümle yeniden 409 almaz ve
 * başkasının değişikliğini ezmez. Liste silinmişse pencere kapanır.
 */
export default function ListDialog({ open, list = null, data, defaults = null, onClose, onSaved, onDeleted }) {
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const limits = { ...DEFAULT_LIMITS, ...(data?.limits || {}) }
  const writableTeams = (Array.isArray(data?.teams) ? data.teams : []).filter((x) => x.can_write)
  const canPersonal = data?.can_personal !== false
  const editing = !!list
  const [form, setForm] = useState({ owner_type: 'USER', team_id: '', name: '', color: DEFAULT_COLOR })
  const [errors, setErrors] = useState({})
  const [busy, setBusy] = useState(false)
  const [banner, setBanner] = useState(null)
  const [current, setCurrent] = useState(null)   // 409 sonrası yeniden okunan liste satırı (sürüm + taban)
  // Sonucu bilinmeyen OLUŞTURMA: aynı ad + sahiplikle sonraki "ad kullanılıyor" (409) büyük olasılıkla ilk denemenin kendisidir
  const unsureCreate = useRef(null)
  const base = editing ? (current && String(current.id) === String(list.id) ? current : list) : null

  useEffect(() => {
    if (!open) return
    setErrors({})
    setBanner(null)
    setCurrent(null)
    unsureCreate.current = null
    if (list) setForm({ owner_type: list.owner_type, team_id: list.team_id != null ? String(list.team_id) : '', name: list.name || '', color: list.color || DEFAULT_COLOR })
    else {
      const ownerType = defaults?.owner_type || (canPersonal ? 'USER' : 'TEAM')
      setForm({ owner_type: ownerType, team_id: defaults?.team_id != null ? String(defaults.team_id) : (writableTeams.length === 1 ? String(writableTeams[0].id) : ''), name: '', color: DEFAULT_COLOR })
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, list?.id])

  if (!open) return null
  const readOnly = editing && list.can_edit === false
  const set = (patch) => {
    setForm((f) => ({ ...f, ...patch }))
    setErrors((e) => { const n = { ...e }; for (const k of Object.keys(patch)) delete n[k]; return n })
  }

  async function save() {
    if (busy || readOnly) return
    const name = form.name.trim()
    const errs = {}
    if (!name) errs.name = t('rm.err.listNameRequired')
    else if (name.length > limits.max_list_name) errs.name = t('rm.err.listNameTooLong', limits.max_list_name)
    if (!editing && form.owner_type === 'TEAM' && !form.team_id) errs.team_id = t('rm.err.teamRequired')
    if (Object.keys(errs).length) { setErrors(errs); return }
    let res
    setBusy(true)
    try {
      if (editing) {
        const body = { version: base.version }
        if (name !== base.name) body.name = name
        if (form.color !== base.color) body.color = form.color
        if (Object.keys(body).length === 1) { onClose(); return }
        res = await api.reminders.updateList(list.id, body)
      } else {
        res = await api.reminders.createList({
          owner_type: form.owner_type, ...(form.owner_type === 'TEAM' ? { team_id: Number(form.team_id) } : {}), name, color: form.color,
        })
      }
    } catch { res = { success: false, status: 0, code: 'NETWORK_ERROR' } } finally { setBusy(false) }
    if (res === null) return
    if (res?.success) {
      toast.success(editing ? t('rm.toast.listSaved') : t('rm.toast.listCreated'))
      onSaved(res.data)
      onClose()
      return
    }
    const code = codeOf(res)
    const createKey = editing ? null : `${form.owner_type}|${form.owner_type === 'TEAM' ? form.team_id : ''}|${name.toLocaleLowerCase('tr')}`
    if (code === 'REMINDER_LIST_NAME_TAKEN') {
      if (createKey && unsureCreate.current === createKey) { await settleNameTakenAfterUnsure(name); return }
      setErrors({ name: t('rm.err.listNameTaken') })
      return
    }
    const fields = serverFieldErrors(res)
    if (fields) { setErrors(fields); return }
    if (code === 'CONCURRENT_MODIFICATION') { await reloadAfterConflict(); return }
    if (code === 'REMINDER_LIST_LIMIT') { setBanner(t('rm.err.listLimit')); return }
    if (isUnsureResult(res)) {
      if (createKey) { unsureCreate.current = createKey; onSaved(null) }   // sayfa da yenilensin
      setBanner(t('rm.err.unsureSave'))
      return
    }
    setBanner(res?.error || t('rm.err.saveFailed'))
  }

  /**
   * Sonucu bilinmeyen oluşturmadan sonra aynı ad "kullanılıyor" dendi (2026-12-24): ilk deneme büyük olasılıkla kaydoldu.
   * Listeler yeniden okunur — aynı sahiplikte o adlı liste varsa oluşturulmuş sayılır ve pencere kapanır; yoksa / okunamazsa
   * ad alanının altında "önceki denemeniz kaydolmuş olabilir" denir (sessiz "ad kullanılıyor" değil).
   */
  async function settleNameTakenAfterUnsure(name) {
    setBusy(true)
    let chk
    try { chk = await api.reminders.list() } catch { chk = null } finally { setBusy(false) }
    const rows = chk?.success && Array.isArray(chk.data?.lists) ? chk.data.lists : null
    const key = name.toLocaleLowerCase('tr')
    const row = rows && rows.find((l) => String(l.name ?? '').trim().toLocaleLowerCase('tr') === key
      && l.owner_type === form.owner_type && (form.owner_type !== 'TEAM' || String(l.team_id) === String(form.team_id)))
    if (row) {
      unsureCreate.current = null
      toast.success(t('rm.toast.listCreatedEarlier'))
      onSaved(row)
      onClose()
      return
    }
    setErrors({ name: t('rm.err.listNameTakenAfterUnsure') })
  }

  /** 409: listeyi yeniden oku, yeni sürümü taban yap (form korunur); silinmişse kapat; okunamazsa eski metin. */
  async function reloadAfterConflict() {
    onSaved(null)   // sayfa da yenilensin
    setBusy(true)
    let res
    try { res = await api.reminders.list() } catch { res = null } finally { setBusy(false) }
    const rows = res?.success && Array.isArray(res.data?.lists) ? res.data.lists : null
    if (!rows) { setBanner(t('rm.err.listConflict')); return }
    const row = rows.find((l) => String(l.id) === String(list.id))
    if (!row) { toast.info(t('rm.err.listGoneNow')); onClose(); return }
    // Kullanıcının bu pencerede DEĞİŞTİRMEDİĞİ alan taze değeri alır; değiştirdiği korunur (başkasının rengi ezilmez)
    const was = base
    setForm((f) => ({
      ...f,
      name: f.name.trim() === String(was?.name ?? '') ? (row.name || '') : f.name,
      color: f.color === (was?.color || DEFAULT_COLOR) ? (row.color || DEFAULT_COLOR) : f.color,
    }))
    setCurrent(row)
    setBanner({ tone: 'warning', text: t('rm.err.listConflictReloaded') })
  }

  async function remove() {
    if (!editing || busy) return
    const yes = await showConfirm({
      title: t('rm.list.deleteTitle'), message: t('rm.list.deleteBody', list.name),
      confirmText: t('rm.list.deleteConfirm'), cancelText: t('rm.cancel'), variant: 'danger',
    })
    if (!yes) return
    setBusy(true)
    let res
    try { res = await api.reminders.deleteList(list.id) } catch { res = { success: false, status: 0 } } finally { setBusy(false) }
    if (res === null) return
    if (res?.success) {
      const moved = Number(res?.data?.moved) || 0
      toast.success(moved ? t('rm.toast.listDeletedMoved', moved) : t('rm.toast.listDeleted'))
      onDeleted(list.id)
      onClose()
      return
    }
    if (codeOf(res) === 'LOCK_CONFLICT') { setBanner({ tone: 'warning', text: t('rm.err.lockConflictRetry') }); return }
    if (isUnsureResult(res)) {
      // Sonuç bilinmiyor: listeler GERÇEKTEN yeniden okunur — liste yoksa silinmiştir; varsa sayfa da yenilenir ve bant
      // "kontrol edin" der. Okuma da başarısızsa "yenilendi" denmez.
      setBusy(true)
      let chk
      try { chk = await api.reminders.list() } catch { chk = null } finally { setBusy(false) }
      const rows = chk?.success && Array.isArray(chk.data?.lists) ? chk.data.lists : null
      if (rows && !rows.some((l) => String(l.id) === String(list.id))) {
        toast.success(t('rm.toast.listDeleted'))
        onDeleted(list.id)
        onClose()
        return
      }
      onSaved(null)
      setBanner({ tone: 'warning', text: rows ? t('rm.err.unsureDelete') : t('rm.err.unsureDeleteUnread') })
      return
    }
    setBanner(res?.error || t('rm.err.deleteFailed'))
  }

  return (
    <ModalShell open={open} onClose={() => { if (!busy) onClose() }} title={editing ? t('rm.list.editTitle') : t('rm.list.newTitle')}
      icon={ListPlus} size="sm" busy={busy} dismissOnBackdrop={false}
      footer={(
        <div className="flex w-full flex-wrap items-center justify-end gap-2">
          {editing && !readOnly && (
            <Button type="button" variant="ghost" className="mr-auto text-destructive hover:text-destructive" disabled={busy}
              onClick={remove} data-slot="rm-list-delete"><Trash2 aria-hidden="true" />{t('rm.list.delete')}</Button>
          )}
          <Button type="button" variant="outline" disabled={busy} onClick={onClose}>{readOnly ? t('rm.close') : t('rm.cancel')}</Button>
          {!readOnly && (
            <Button type="button" disabled={busy} onClick={save} data-slot="rm-list-save">
              {busy && <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" />}
              {editing ? t('rm.dlg.save') : t('rm.list.create')}
            </Button>
          )}
        </div>
      )}>
      <div className="flex min-w-0 flex-col" data-slot="rm-list-dialog">
        {banner && (
          <div data-slot="rm-list-banner" className="mb-3 min-w-0">
            <AlertBanner tone={typeof banner === 'object' ? banner.tone : 'danger'}>{typeof banner === 'object' ? banner.text : banner}</AlertBanner>
          </div>
        )}
        <fieldset disabled={readOnly} className="m-0 flex min-w-0 flex-col border-0 p-0">
          {!editing && (
            <Field label={t('rm.form.owner')} name="owner_type">
              {({ labelId }) => (
                <div role="group" aria-labelledby={labelId}>
                  <SegmentedControl value={form.owner_type} ariaLabel={t('rm.form.owner')} itemClassName="flex-1 max-sm:h-10"
                    onChange={(v) => set({ owner_type: v })}
                    options={[
                      { value: 'USER', label: t('rm.personal'), disabled: !canPersonal },
                      { value: 'TEAM', label: t('rm.team'), disabled: writableTeams.length === 0 },
                    ]} />
                </div>
              )}
            </Field>
          )}
          {!editing && form.owner_type === 'TEAM' && (
            <Field label={t('rm.form.team')} required name="team_id" error={errors.team_id}>
              {({ id, describedBy, invalid }) => (
                <SearchableSelect id={id} wrapLabels ariaDescribedBy={describedBy} ariaInvalid={invalid} value={form.team_id}
                  placeholder={t('rm.form.teamPick')} onChange={(v) => set({ team_id: String(v || '') })}
                  options={writableTeams.map((x) => ({ value: String(x.id), label: x.name }))} />
              )}
            </Field>
          )}
          <Field label={t('rm.list.name')} required name="name" error={errors.name}>
            {({ id, describedBy, invalid }) => (
              <Input id={id} value={form.name} autoFocus aria-describedby={describedBy} aria-invalid={invalid}
                data-slot="rm-list-name" onChange={(e) => set({ name: e.target.value })} />
            )}
          </Field>
          <ColorPicker value={form.color} onChange={(c) => set({ color: c })} label={t('rm.list.color')} disabled={readOnly} />
        </fieldset>
      </div>
    </ModalShell>
  )
}
