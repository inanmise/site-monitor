import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Bell, CheckCircle2, Flag, Mail, Plus, RefreshCw, Trash2, X } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { serverFieldErrors, focusFormError } from '../../utils/formErrors.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Input } from '@/components/shadcn/input'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Switch } from '@/components/shadcn/switch'
import { Textarea } from '@/components/shadcn/textarea'
import { cn } from '@/lib/utils'
import AlertBanner from '../ui/AlertBanner.jsx'
import Field from '../ui/Field.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import SmartDateTimeField from '../ui/SmartDateTimeField.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import TagInput from '../ui/TagInput.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { useToast } from '../ui/Toast.jsx'
import { CaptureStopNotice, useCaptureScope } from '../techerror/capture/CaptureParts.jsx'
import ReminderImages from './ReminderImages.jsx'
import ColorPicker from './ColorPicker.jsx'
import {
  DEFAULT_LIMITS, PRIORITIES, REPEAT_UNITS, codeOf, diffBody, formToBody, isoMs, istanbulWallNow, newSubtask, reapplyEdits,
  savedBodyLanded, tagList, toForm, validateForm,
} from './reminderModel.js'
import { dayText } from './reminderFormat.js'

/** UTC damgası → İstanbul "20.12.2026 14:30" (dil); okunamazsa "—". */
export function stampText(v, lang = 'tr') {
  const ms = isoMs(v)
  if (!Number.isFinite(ms)) return '—'
  return new Date(ms).toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', {
    timeZone: 'Europe/Istanbul', day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit',
  })
}

/**
 * Hatırlatma ekleme / düzenleme penceresi (2026-12-11). Yeni kayıtta tam gövde, düzenlemede YALNIZ değişen alanlar +
 * `version` (`diffBody`); değişiklik yoksa istek gitmez. Satır içi "Yeni liste" (ad + renk) aynı istekle oluşur. Görseller
 * yalnız KAYITLI hatırlatmada (yeni kayıtta "önce kaydedin" notu). Alan hataları alanın altında (`data-field`); sunucunun
 * 400 alanları da. 409 `CONCURRENT_MODIFICATION` → kim değiştirdiyse bant + "Son hâlini yükle": taze kayıt yeni taban olur,
 * kullanıcının bu pencerede yaptığı değişiklikler üstüne yeniden uygulanır (`reapplyEdits` — yazılan metin kaybolmaz, okuma
 * başarısızsa form olduğu gibi kalır) ve kayıt yeni sürümle gider. Sonucu bilinmeyen DÜZENLEME (zaman aşımı / ağ / 502–504)
 * kaydı yeniden okur (`settleUnsureEdit`): kaydolmadıysa "yeniden kaydedebilirsiniz", kaydolduysa pencere kapanır (ya da
 * sonradan yazılanlar taze kaydın üstüne uygulanır), başkası da yazdıysa çakışma bandı; "Son hâli yükle" kaydolmuş yeni alt
 * görevi ikinci kez eklemez. Sonucu bilinmeyen YENİ kayıt pencereyi kapatır, listeyi yeniler ve "yeniden oluşturmadan önce listeyi kontrol edin"
 * der — ikinci "Kaydet" çift kayıt açmaz. 503 LOCK_CONFLICT: pencere açık, "birkaç saniye sonra yeniden kaydedin".
 *
 * Props: `open`, `reminderId` (null = yeni), `initial` (yeni kayıt varsayılanları: owner_type, team_id, list_id, flagged;
 * isteğe bağlı `prefill` {title, notes, url, due_date} — başka bir sayfadan önceden doldurulan yeni kayıt, ör. kuantum KRİTİK sertifika),
 * `data` (sayfanın son okuması: lists, teams, can_personal, limits, settings, items), `onClose()`, `onSaved(reminder)`,
 * `onDeleted(id)`, `onChanged()` (görsel ekleme / silme — liste sayaçları için).
 */
export default function ReminderDialog({ open, reminderId = null, initial = null, data, onClose, onSaved, onDeleted, onChanged }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const limits = { ...DEFAULT_LIMITS, ...(data?.limits || {}) }
  const sendTime = data?.settings?.send_time || '09:00'
  const teams = useMemo(() => (Array.isArray(data?.teams) ? data.teams : []), [data?.teams])
  const writableTeams = useMemo(() => teams.filter((x) => x.can_write), [teams])
  const canPersonal = data?.can_personal !== false
  const editing = reminderId != null

  const [detail, setDetail] = useState(null)
  const [loadState, setLoadState] = useState(editing ? 'loading' : 'ok')   // loading | ok | failed | gone
  const [form, setForm] = useState(null)
  const [baseline, setBaseline] = useState(null)
  const [errors, setErrors] = useState({})
  const [saving, setSaving] = useState(false)
  const [conflict, setConflict] = useState(null)
  const [reloading, setReloading] = useState(false)
  const [banner, setBanner] = useState(null)
  const [dateProblem, setDateProblem] = useState(false)
  const [subDraft, setSubDraft] = useState('')
  const bodyRef = useRef(null)
  const seq = useRef(0)
  // Yanıt geldiği ANDAKİ form / taban (409 sonrası yeniden okuma sırasında yazılanlar da korunsun — tıklama anının kopyası değil)
  const formRef = useRef(form)
  formRef.current = form
  const baselineRef = useRef(baseline)
  baselineRef.current = baseline
  // Tarih temizlenince tutulan yineleme: tarih yeniden seçilince ve kullanıcı yinelemeyi bu arada değiştirmediyse geri gelir
  const [heldRepeat, setHeldRepeat] = useState(null)
  // Sonucu ÇÖZÜLEMEYEN (okuma başarısız / başkası da yazmış) kaydetmenin gönderdiği yeni alt görev başlıkları: ardından gelen
  // 409 "Son hâli yükle" yalnız bunları tazedeki aynı başlıklı satırla eşleştirir (kendi kaydolmuş alt görevi çift açılmaz;
  // başkasının eklediği aynı başlık kullanıcınınkini yutmaz). Kaydetmenin kaydolmadığı / kaydolduğu anlaşılınca temizlenir.
  const pendingNewRef = useRef(null)

  useCaptureScope()

  const defaultsFor = useCallback(() => {
    const ownerType = initial?.owner_type || (canPersonal ? 'USER' : 'TEAM')
    return {
      owner_type: ownerType,
      team_id: initial?.team_id ?? (ownerType === 'TEAM' && writableTeams.length === 1 ? writableTeams[0].id : null),
      list_id: initial?.list_id ?? null,
      flagged: initial?.flagged === true,
      send_time: sendTime,
      // Kuantum paket K-D: başka bir ekrandan önceden doldurulan başlık / not / bağlantı / gün (yalnız yeni kayıt)
      prefill: initial?.prefill && typeof initial.prefill === 'object' ? initial.prefill : null,
    }
  }, [initial, canPersonal, writableTeams, sendTime])

  const loadDetail = useCallback(async () => {
    if (!editing) return
    const my = ++seq.current
    setLoadState('loading')
    let res
    try { res = await api.reminders.get(reminderId) } catch { res = { success: false, status: 0 } }
    if (my !== seq.current) return
    if (res?.success && res.data && typeof res.data === 'object') {
      const d = res.data
      setDetail(d)
      const f = toForm(d, { send_time: sendTime })
      setForm(f)
      setBaseline(f)
      setErrors({})
      setConflict(null)
      setLoadState('ok')
      return
    }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    setLoadState(status === 404 ? 'gone' : 'failed')
  }, [editing, reminderId, sendTime])

  useEffect(() => {
    if (!open) return
    setBanner(null)
    setConflict(null)
    setErrors({})
    setSubDraft('')
    setReloading(false)
    setHeldRepeat(null)
    pendingNewRef.current = null
    if (editing) {
      setForm(null)
      setDetail(null)
      loadDetail()
    } else {
      const f = toForm(null, defaultsFor())
      setForm(f)
      setBaseline(f)
      setDetail(null)
      setLoadState('ok')
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, reminderId])

  /**
   * 409 sonrası "Son hâli yükle": kayıt yeniden okunur, yeni taban olur; kullanıcının değişiklikleri (form ↔ eski taban)
   * üstüne uygulanır. Okuma başarısızsa form dokunulmadan kalır (bant söyler).
   */
  async function reloadKeepingEdits() {
    if (!editing || reloading || !form || !baseline) return
    const my = ++seq.current
    setReloading(true)
    let res
    try {
      try { res = await api.reminders.get(reminderId) } catch { res = { success: false, status: 0 } }
    } finally {
      setReloading(false)   // yerini başkasına bırakan okuma da düğmeyi kilitli bırakmaz
    }
    if (my !== seq.current) return   // geç kalan / yerini başkasına bırakan yanıt yok sayılır
    if (res?.success && res.data && typeof res.data === 'object') {
      const d = res.data
      const fresh = toForm(d, { send_time: sendTime })
      // Değişiklikler YANIT anındaki formdan alınır: okuma sürerken yazılan da korunur
      const mine = formRef.current
      const was = baselineRef.current
      if (!mine || !was) return
      const { form: merged, changed } = reapplyEdits(mine, was, fresh, { savedNew: pendingNewRef.current || false })
      pendingNewRef.current = null
      setDetail(d)
      setBaseline(fresh)
      setForm(merged)
      setErrors({})
      setConflict(null)
      setBanner({ tone: 'info', text: changed.length ? t('rm.conflict.reapplied', changed.length) : t('rm.conflict.reloadedNoEdits') })
      return
    }
    const status = Number(res?.errorInfo?.status ?? res?.status)
    setBanner({ tone: 'danger', text: status === 404 ? t('rm.conflict.goneNow') : t('rm.conflict.reloadFailed') })
  }

  const readOnly = editing && detail?.can_edit === false
  const set = (patch) => {
    setForm((f) => ({ ...f, ...patch }))
    setErrors((e) => {
      const keys = Object.keys(patch)
      if (!keys.some((k) => e[k])) return e
      const next = { ...e }
      for (const k of keys) delete next[k]
      if (patch.list_id != null || patch.new_list_name != null) delete next['new_list.name']
      return next
    })
  }
  /**
   * Tarih alanı. Temizlenince yineleme "yok" olur (tarihsiz hatırlatma yinelenmez) ama önceki yineleme TUTULUR: tarih yeniden
   * seçilince — kullanıcı yinelemeyi bu arada değiştirmediyse (tarihsizken seçici kapalıdır) — geri gelir.
   */
  const changeDue = (v) => {
    if (v) {
      if (heldRepeat && !form?.due_at && form?.repeat_unit === 'NONE') {
        set({ due_at: v, repeat_unit: heldRepeat.unit, repeat_every: heldRepeat.every })
      } else set({ due_at: v })
      setHeldRepeat(null)
      return
    }
    if (form?.repeat_unit && form.repeat_unit !== 'NONE') setHeldRepeat({ unit: form.repeat_unit, every: form.repeat_every })
    set({ due_at: '', repeat_unit: 'NONE' })
  }

  // ── Takım üyeleri (sorumlu kişi) ───────────────────────────────────────────────────────────────────────────────────
  const [members, setMembers] = useState({ state: 'idle', items: [] })
  const memberSeq = useRef(0)
  const teamId = form?.owner_type === 'TEAM' ? form.team_id : ''
  const loadMembers = useCallback(async (tid) => {
    const my = ++memberSeq.current
    if (!tid) { setMembers({ state: 'idle', items: [] }); return }
    setMembers({ state: 'loading', items: [] })
    let res
    try { res = await api.reminders.teamMembers(tid) } catch { res = { success: false, status: 0 } }
    if (my !== memberSeq.current) return
    if (res?.success && Array.isArray(res.data)) setMembers({ state: 'ok', items: res.data })
    else {
      // Uç ilk hatırlatma sürümünden beri var: 404 = takım pasif / silinmiş / okunamıyor (eski sunucu DEĞİL); yalnız 405 desteklenmiyor
      const status = Number(res?.errorInfo?.status ?? res?.status)
      setMembers({ state: status === 404 ? 'unavailable' : status === 405 ? 'unsupported' : 'failed', items: [] })
    }
  }, [])
  useEffect(() => { if (open && !readOnly) loadMembers(teamId) }, [open, teamId, readOnly, loadMembers])

  /**
   * Sorumlu kişi seçenekleri: sunucu yalnız ETKİN üyeleri döner. Kayıtlı sorumlu listede yoksa: üye listesi OKUNDUYSA
   * "takımda değil" (sunucunun durumu "pasif" diyorsa "pasif"); okunamadıysa / okunmadıysa (salt okunur görünüm, pasif takım)
   * üyelik BİLİNMEZ — sunucunun kendi durumu (`responsible_state`) varsa o, yoksa yalnız ad (2026-12-24: her durumda "takımda
   * değil" yazıyordu).
   */
  const memberOptions = useMemo(() => {
    const opts = [{ value: '', label: t('rm.form.respNone') }]
    for (const m of members.items) opts.push({ value: String(m.user_id), label: m.name || t('rm.resp.unknownName') })
    const cur = form?.responsible_user_id
    if (cur && !opts.some((o) => o.value === String(cur))) {
      const stored = String(detail?.responsible_user_id ?? '') === String(cur)
      const name = (stored && detail?.responsible_name) || t('rm.resp.unknownName')
      const st = stored ? detail?.responsible_state : null
      const note = st === 'inactive' ? t('rm.resp.inactiveShort')
        : st === 'left' || (members.state === 'ok' && st !== 'deleted') ? t('rm.resp.notMember') : null
      opts.push({ value: String(cur), label: note ? `${name} (${note})` : name })
    }
    return opts
  }, [members.items, members.state, form?.responsible_user_id, detail?.responsible_user_id, detail?.responsible_name,
    detail?.responsible_state, t])

  /**
   * Takım seçenekleri: yazılabilir takımlar. Düzenlenen kaydın KENDİ takımı listede yoksa (sonradan pasife alındı ya da
   * yazma yetkisi bu listede görünmüyor) "mevcut takım" olarak eklenir — kayıt takımı değiştirmeden kaydedilebilir.
   */
  const ownTeamId = editing && baseline?.owner_type === 'TEAM' ? baseline.team_id : ''
  const ownTeamListed = !ownTeamId || writableTeams.some((x) => String(x.id) === String(ownTeamId))
  const teamOptions = useMemo(() => {
    const opts = writableTeams.map((x) => ({ value: String(x.id), label: x.name }))
    if (!ownTeamListed) {
      const name = detail?.team_name || teams.find((x) => String(x.id) === String(ownTeamId))?.name || t('rm.form.teamUnnamed')
      opts.unshift({ value: String(ownTeamId), label: `${name} (${t('rm.form.teamCurrent')})` })
    }
    return opts
  }, [writableTeams, ownTeamListed, ownTeamId, detail?.team_name, teams, t])

  // ── Liste seçenekleri (aynı sahiplik) ──────────────────────────────────────────────────────────────────────────────
  const listOptions = useMemo(() => {
    const all = Array.isArray(data?.lists) ? data.lists : []
    if (!form) return []
    return all.filter((l) => (form.owner_type === 'TEAM'
      ? l.owner_type === 'TEAM' && String(l.team_id) === String(form.team_id)
      : l.owner_type === 'USER'))
  }, [data?.lists, form])

  const tagSuggestions = useMemo(() => {
    const out = new Set()
    for (const it of Array.isArray(data?.items) ? data.items : []) for (const x of it.tags || []) out.add(x)
    return [...out].slice(0, 200)
  }, [data?.items])

  if (!open) return null

  function errorText(key) {
    const e = errors[key]
    if (!e) return undefined
    if (typeof e === 'string') return e
    return t(e.key, ...(e.params || []))
  }

  /**
   * Sonucu bilinmeyen DÜZENLEMEDEN sonra kayıt yeniden okunur (2026-12-24): sürüm aynıysa kaydolmamıştır ("yeniden
   * kaydedebilirsiniz"); sürüm ilerlemiş ve gönderilen gövde tazede aynıysa kaydolmuştur — bu arada bir şey yazılmadıysa
   * pencere kapanır, yazıldıysa taze kayıt yeni taban olur ve sonradan yazılanlar üstüne uygulanır (alt görev çift açılmaz);
   * sürüm ilerlemiş ama gövde tutmuyorsa başkası da yazmıştır → çakışma bandı. Okuma başarısızsa yazılanlar korunur ve bant
   * "yeniden kaydederseniz çakışma bandı çıkabilir" der. `sentBaseline` / `knownListIds` kaydetme ANINDAKİ taban ve
   * bilinen listelerdir ("Yeni liste" gerçekten oluştu mu — `savedBodyLanded`; arkadaki liste yenilemesi onları değiştirmez).
   */
  async function settleUnsureEdit(sentBody, sentForm, sentBaseline, knownListIds) {
    const my = ++seq.current
    // Varsayılan: sonuç çözülemedi (okuma başarısız, ya da başkası da yazmış) → bu kaydetmenin yeni alt görevleri bekler
    pendingNewRef.current = (Array.isArray(sentBody?.subtasks) ? sentBody.subtasks : []).filter((s) => s?.id == null).map((s) => s.title)
    let chk
    try { chk = await api.reminders.get(reminderId) } catch { chk = { success: false, status: 0 } }
    if (my !== seq.current) return
    if (!(chk?.success && chk.data && typeof chk.data === 'object')) {
      const status = Number(chk?.errorInfo?.status ?? chk?.status)
      setBanner({ tone: 'warning', text: status === 404 ? t('rm.conflict.goneNow') : t('rm.err.unsureSaveKept') })
      return
    }
    const d = chk.data
    const sentVersion = sentBody?.version
    if (sentVersion != null && d.version != null && Number(d.version) === Number(sentVersion)) {
      pendingNewRef.current = null   // kaydolmadı: kimliksiz alt görevler gerçekten yeni
      setBanner({ tone: 'warning', text: t('rm.err.unsureNotSaved') })
      return
    }
    const fresh = toForm(d, { send_time: sendTime })
    const landed = savedBodyLanded(sentBody, fresh, { baseline: sentBaseline, listName: d.list_name, knownListIds })
    if (sentVersion == null || d.version == null || !landed) {
      setConflict({ by: d.updated_by_name || null })
      return
    }
    pendingNewRef.current = null   // kaydolduğu anlaşıldı: eşleştirme aşağıda bir kez yapılır
    const mine = formRef.current
    if (!mine || JSON.stringify(mine) === JSON.stringify(sentForm)) {
      toast.success(t('rm.toast.saved'))
      onSaved(d)
      onClose()
      return
    }
    // Yalnız burada: gönderilen yeni alt görevler kaydolmuştu — sonradan yazılanlar uygulanırken çift açılmaz, tik taşınır
    const { form: merged } = reapplyEdits(mine, sentForm, fresh, { savedNew: true })
    setDetail(d)
    setBaseline(fresh)
    setForm(merged)
    setErrors({})
    setConflict(null)
    setBanner({ tone: 'info', text: t('rm.err.unsureLanded') })
  }

  async function save() {
    if (!form || saving || readOnly) return
    setBanner(null)
    const errs = validateForm(form, limits, { teams, baseline: editing ? baseline : null })
    if (dateProblem) errs.due_at = { key: 'rm.err.dateUnreadable' }
    if (Object.keys(errs).length) {
      setErrors(errs)
      requestAnimationFrame(() => focusFormError(errs, bodyRef.current))
      return
    }
    let res
    let sentBody = null
    const sentForm = form
    const sentBaseline = baseline
    const knownListIds = (Array.isArray(data?.lists) ? data.lists : []).map((l) => String(l.id))
    if (editing) {
      const body = diffBody(form, baseline)
      if (!Object.keys(body).length) {
        toast.info?.(t('rm.toast.noChange'))
        onClose()
        return
      }
      body.version = detail?.version
      sentBody = body
      setSaving(true)
      try { res = await api.reminders.update(reminderId, body) } catch { res = { success: false, status: 0, code: 'NETWORK_ERROR' } }
    } else {
      setSaving(true)
      try { res = await api.reminders.create(formToBody(form)) } catch { res = { success: false, status: 0, code: 'NETWORK_ERROR' } }
    }
    if (editing && res !== null && !res?.success && isUnsureResult(res) && codeOf(res) !== 'LOCK_CONFLICT') {
      // Sonuç bilinmiyor: liste arkada yenilenir; kayıt yeniden okunurken "Kaydet" kilitli kalır (çift gönderim yok).
      // 503 LOCK_CONFLICT sonuçlu bir yanıttır (sunucu işlemi geri aldı) — aşağıda kendi bandıyla işlenir.
      onSaved(null)
      try { await settleUnsureEdit(sentBody, sentForm, sentBaseline, knownListIds) } finally { setSaving(false) }
      return
    }
    setSaving(false)
    if (res === null) return
    if (res?.success) {
      toast.success(editing ? t('rm.toast.saved') : t('rm.toast.created'))
      onSaved(res.data && typeof res.data === 'object' ? res.data : null)
      onClose()
      return
    }
    const code = codeOf(res)
    if (code === 'CONCURRENT_MODIFICATION') {
      setConflict({ by: res?.updated_by_name || res?.updated_by || null })
      return
    }
    // Kilit çatışması (503 LOCK_CONFLICT): sunucu işlemi geri aldı — pencere açık kalır, yazılanlar korunur, birkaç saniye
    // sonra yeniden "Kaydet". (Oluşturma tek işlemdir: kilit çatışmasında kayıt oluşmaz.)
    if (code === 'LOCK_CONFLICT') {
      setBanner({ tone: 'warning', text: t('rm.err.lockConflict') })
      return
    }
    // Sonuç bilinmiyor (zaman aşımı / ağ / 502–504) — düzenleme yukarıda yeniden okunarak sonuçlandı (`settleUnsureEdit`).
    // Yeni kayıtta pencere kapanır, liste yenilenir; ikinci "Kaydet" çift kayıt açamaz.
    if (isUnsureResult(res)) {
      onSaved(null)
      toast.error(t('rm.err.unsureCreate'), { duration: 10000 })
      onClose()
      return
    }
    const fields = serverFieldErrors(res)
    if (fields) {
      setErrors(fields)
      requestAnimationFrame(() => focusFormError(fields, bodyRef.current))
      return
    }
    const known = { REMINDER_LIMIT: 'rm.err.limit', REMINDER_LIST_LIMIT: 'rm.err.listLimit', REMINDER_LIST_NAME_TAKEN: 'rm.err.listNameTaken' }[code]
    setBanner({ tone: 'danger', text: known ? t(known) : (typeof res?.error === 'string' && res.error.trim() ? res.error : t('rm.err.saveFailed')) })
    if (code === 'REMINDER_LIST_NAME_TAKEN') setErrors((e) => ({ ...e, 'new_list.name': { key: 'rm.err.listNameTaken' } }))
  }

  async function remove() {
    if (!editing || saving) return
    const yes = await showConfirm({
      title: t('rm.delete.title'), message: t('rm.delete.body', detail?.title || ''),
      confirmText: t('rm.delete.confirm'), cancelText: t('rm.cancel'), variant: 'danger',
    })
    if (!yes) return
    setSaving(true)
    let res
    try { res = await api.reminders.remove(reminderId) } catch { res = { success: false, status: 0 } } finally { setSaving(false) }
    if (res === null) return
    const deleted = () => {
      toast.success(t('rm.toast.deleted'))
      onDeleted(reminderId)
      onClose()
    }
    if (res?.success || Number(res?.errorInfo?.status ?? res?.status) === 404) { deleted(); return }
    if (codeOf(res) === 'LOCK_CONFLICT') { setBanner({ tone: 'warning', text: t('rm.err.lockConflictRetry') }); return }
    if (isUnsureResult(res)) {
      // Sonuç bilinmiyor: kayıt yeniden okunur — yoksa silinmiştir; varsa liste yenilenir ve bant "kontrol edin" der
      let check
      try { check = await api.reminders.get(reminderId) } catch { check = { success: false, status: 0 } }
      if (Number(check?.errorInfo?.status ?? check?.status) === 404) { deleted(); return }
      onSaved(null)
      setBanner({ tone: 'warning', text: t('rm.err.unsureDelete') })
      return
    }
    setBanner({ tone: 'danger', text: res?.error || t('rm.err.deleteFailed') })
  }

  function addSub() {
    const title = subDraft.trim()
    if (!title) return
    if ((form.subtasks || []).length >= limits.max_subtasks) {
      setErrors((e) => ({ ...e, subtasks: { key: 'rm.err.subtasksTooMany', params: [limits.max_subtasks] } }))
      return
    }
    set({ subtasks: [...(form.subtasks || []), newSubtask(title.slice(0, limits.max_subtask_title))] })
    setSubDraft('')
  }
  const updateSub = (key, patch) => set({ subtasks: form.subtasks.map((s) => (s.key === key ? { ...s, ...patch } : s)) })
  const removeSub = (key) => set({ subtasks: form.subtasks.filter((s) => s.key !== key) })

  const title = editing ? (readOnly ? t('rm.dlg.view') : t('rm.dlg.edit')) : t('rm.dlg.new')
  const dated = !!form?.due_at
  const subs = form?.subtasks || []
  const subsDone = subs.filter((s) => s.done).length

  const footer = (
    <div className="flex w-full flex-wrap items-center justify-end gap-2">
      {editing && !readOnly && loadState === 'ok' && (
        <Button type="button" variant="ghost" className="mr-auto text-destructive hover:text-destructive"
          disabled={saving} onClick={remove} data-slot="rm-dlg-delete">
          <Trash2 aria-hidden="true" />{t('rm.dlg.delete')}
        </Button>
      )}
      <Button type="button" variant="outline" disabled={saving} onClick={onClose} data-slot="rm-dlg-cancel">
        {readOnly ? t('rm.close') : t('rm.cancel')}
      </Button>
      {!readOnly && loadState === 'ok' && (
        <Button type="button" disabled={saving || !!conflict} onClick={save} data-slot="rm-dlg-save">
          {saving && <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" />}
          {editing ? t('rm.dlg.save') : t('rm.dlg.create')}
        </Button>
      )}
    </div>
  )

  return (
    <ModalShell open={open} onClose={() => { if (!saving) onClose() }} title={title} icon={Bell} size="lg" busy={saving}
      scrollBody dismissOnBackdrop={false} footer={footer} bodyRef={bodyRef}>
      <div className="flex min-w-0 flex-col gap-1" data-slot="rm-dialog" data-mode={editing ? 'edit' : 'new'}>
        {loadState === 'loading' && <StatusBlock loading title={t('rm.dlg.loading')} />}
        {loadState === 'failed' && (
          <StatusBlock tone="danger" title={t('rm.dlg.loadFailed')} description={t('rm.dlg.loadFailedBody')}
            actions={<Button type="button" variant="outline" onClick={loadDetail} data-slot="rm-dlg-retry"><RefreshCw aria-hidden="true" />{t('rm.retry')}</Button>} />
        )}
        {loadState === 'gone' && <StatusBlock tone="neutral" title={t('rm.dlg.gone')} description={t('rm.dlg.goneBody')} />}
        {loadState === 'ok' && form && (
          <>
            {conflict && (
              <div data-slot="rm-dlg-conflict" className="mb-3 min-w-0 last:mb-0"><AlertBanner tone="warning" title={t('rm.conflict.title')}
                actions={(
                  <Button type="button" size="sm" variant="outline" onClick={reloadKeepingEdits} disabled={reloading} data-slot="rm-dlg-reload">
                    {reloading && <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" />}
                    {t('rm.conflict.reload')}
                  </Button>
                )}>
                {conflict.by ? t('rm.conflict.bodyBy', conflict.by) : t('rm.conflict.body')}
              </AlertBanner></div>
            )}
            {banner && <div data-slot="rm-dlg-banner" className="mb-3 min-w-0 last:mb-0"><AlertBanner tone={banner.tone}>{banner.text}</AlertBanner></div>}
            {readOnly && <div data-slot="rm-dlg-readonly" className="mb-3 min-w-0 last:mb-0"><AlertBanner tone="info">{t('rm.dlg.readOnlyNote')}</AlertBanner></div>}
            {detail?.status === 'DONE' && (
              <div data-slot="rm-dlg-done" className="mb-3 min-w-0 last:mb-0"><AlertBanner tone="success">
                {t('rm.dlg.doneNote', detail.done_by_name || '—', stampText(detail.done_at, lang))}
                {detail.done_note ? ` — ${detail.done_note}` : ''}
              </AlertBanner></div>
            )}

            <fieldset disabled={readOnly} className="m-0 flex min-w-0 flex-col border-0 p-0">
              <Field label={t('rm.form.title')} required name="title" error={errorText('title')}>
                {({ id, describedBy, invalid }) => (
                  <Input id={id} value={form.title} maxLength={limits.max_title + 50} autoFocus={!editing}
                    aria-describedby={describedBy} aria-invalid={invalid} data-slot="rm-f-title"
                    onChange={(e) => set({ title: e.target.value })} />
                )}
              </Field>

              {!editing ? (
                <Field label={t('rm.form.owner')} name="owner_type" error={errorText('owner_type')}
                  hint={form.owner_type === 'TEAM' ? t('rm.form.ownerTeamHint') : t('rm.form.ownerPersonalHint')}>
                  {({ labelId }) => (
                    <div role="group" aria-labelledby={labelId}>
                      <SegmentedControl value={form.owner_type} ariaLabel={t('rm.form.owner')}
                        itemClassName="flex-1 max-sm:h-10"
                        onChange={(v) => set({ owner_type: v, list_id: '', team_id: v === 'TEAM' && writableTeams.length === 1 ? String(writableTeams[0].id) : form.team_id, responsible_user_id: '' })}
                        options={[
                          { value: 'USER', label: t('rm.personal'), disabled: !canPersonal },
                          { value: 'TEAM', label: t('rm.team'), disabled: writableTeams.length === 0 },
                        ]} />
                    </div>
                  )}
                </Field>
              ) : (
                <p className="mb-3.5 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-f-owner-ro">
                  {form.owner_type === 'TEAM' ? t('rm.form.ownerIsTeam') : t('rm.form.ownerIsPersonal')}
                </p>
              )}

              {form.owner_type === 'TEAM' && (
                <Field label={t('rm.form.team')} required name="team_id" error={errorText('team_id')}
                  hint={!editing ? undefined : ownTeamListed ? t('rm.form.teamMoveHint') : t('rm.form.teamNotListed')}>
                  {({ id, describedBy, invalid }) => (
                    <SearchableSelect id={id} wrapLabels ariaDescribedBy={describedBy} ariaInvalid={invalid}
                      value={form.team_id} placeholder={t('rm.form.teamPick')}
                      onChange={(v) => set({ team_id: String(v || ''), list_id: '', responsible_user_id: '' })}
                      options={teamOptions} />
                  )}
                </Field>
              )}

              <Field label={t('rm.form.list')} name="list_id" error={errorText('list_id')}>
                {({ id, describedBy }) => (
                  <NativeSelect id={id} value={form.list_id} aria-describedby={describedBy} data-slot="rm-f-list"
                    onChange={(e) => set({ list_id: e.target.value })} className="w-full">
                    <NativeSelectOption value="">{t('rm.list.none')}</NativeSelectOption>
                    {listOptions.map((l) => <NativeSelectOption key={l.id} value={String(l.id)}>{l.name}</NativeSelectOption>)}
                    <NativeSelectOption value="new">{t('rm.list.newOption')}</NativeSelectOption>
                  </NativeSelect>
                )}
              </Field>
              {form.list_id === 'new' && (
                <div className="mb-3.5 flex min-w-0 flex-col gap-2 rounded-lg border bg-muted/30 p-3" data-slot="rm-f-newlist">
                  <Field label={t('rm.list.name')} required name="new_list.name" error={errorText('new_list.name')} className="mb-0">
                    {({ id, describedBy, invalid }) => (
                      <Input id={id} value={form.new_list_name} aria-describedby={describedBy} aria-invalid={invalid}
                        data-slot="rm-f-newlist-name" onChange={(e) => set({ new_list_name: e.target.value })} />
                    )}
                  </Field>
                  <ColorPicker value={form.new_list_color} onChange={(c) => set({ new_list_color: c })} label={t('rm.list.color')} />
                </div>
              )}

              <Field label={t('rm.form.due')} name="due_at" error={errorText('due_at')} hint={t('rm.form.dueHint', sendTime)}>
                {({ id, describedBy, invalid }) => (
                  <SmartDateTimeField id={id} value={form.due_at} presetMode="future" clearable label={t('rm.form.due')}
                    describedBy={describedBy} invalid={invalid} onProblem={setDateProblem} nowFn={istanbulWallNow}
                    onChange={changeDue} />
                )}
              </Field>
              {dated && (
                <label className="flex min-h-10 cursor-pointer items-start gap-3 text-sm" data-slot="rm-f-all-day">
                  <Checkbox checked={!!form.all_day} className="mt-0.5"
                    onCheckedChange={(v) => set({ all_day: v === true })} aria-describedby="rm-f-all-day-hint" />
                  <span className="min-w-0 [overflow-wrap:anywhere]">
                    <span className="font-medium">{t('rm.form.allDay')}</span>
                    <span id="rm-f-all-day-hint" className="block text-xs text-muted-foreground">{t('rm.form.allDayHint', sendTime)}</span>
                  </span>
                </label>
              )}

              <div className="grid min-w-0 gap-x-4 sm:grid-cols-2">
                <Field label={t('rm.form.repeat')} name="repeat_unit" error={errorText('repeat_unit')}
                  hint={!dated
                    ? (heldRepeat ? t('rm.form.repeatHeld', t(`rm.repeat.unit.${heldRepeat.unit}`)) : t('rm.form.repeatNeedsDate'))
                    : undefined}>
                  {({ id, describedBy }) => (
                    <NativeSelect id={id} value={form.repeat_unit} disabled={!dated && form.repeat_unit === 'NONE'} aria-describedby={describedBy}
                      data-slot="rm-f-repeat" className="w-full" onChange={(e) => set({ repeat_unit: e.target.value })}>
                      {REPEAT_UNITS.map((u) => <NativeSelectOption key={u} value={u}>{t(`rm.repeat.unit.${u}`)}</NativeSelectOption>)}
                    </NativeSelect>
                  )}
                </Field>
                {dated && form.repeat_unit !== 'NONE' && (
                  <Field label={form.repeat_unit === 'MONTH' ? t('rm.form.everyMonths') : t('rm.form.everyYears')}
                    name="repeat_every" error={errorText('repeat_every')}>
                    {({ id, describedBy, invalid }) => (
                      <Input id={id} type="number" inputMode="numeric" min={1}
                        max={form.repeat_unit === 'MONTH' ? limits.max_every_months : limits.max_every_years}
                        value={form.repeat_every} aria-describedby={describedBy} aria-invalid={invalid} data-slot="rm-f-every"
                        onChange={(e) => set({ repeat_every: e.target.value })} />
                    )}
                  </Field>
                )}
              </div>

              {dated && (
                <Field label={t('rm.form.leads')} name="lead_days" error={errorText('lead_days')}
                  hint={t('rm.form.leadsHint', limits.max_lead_values)}>
                  {({ id, describedBy, invalid }) => (
                    <div className="flex min-w-0 flex-col gap-2">
                      <Input id={id} value={form.lead_days} inputMode="numeric" aria-describedby={describedBy} aria-invalid={invalid}
                        placeholder="90, 30, 7" data-slot="rm-f-leads" onChange={(e) => set({ lead_days: e.target.value })} />
                      <div className="flex flex-wrap gap-1.5" data-slot="rm-f-lead-presets">
                        {[[90, 30, 7], [30, 7, 1], [7, 1], []].map((p) => (
                          <Button key={p.join('-') || 'none'} type="button" size="sm" variant="outline"
                            className="h-auto min-h-8 pointer-coarse:min-h-10" onClick={() => set({ lead_days: p.join(', ') })}>
                            {p.length ? t('rm.lead.preset', p.join(', ')) : t('rm.lead.presetNone')}
                          </Button>
                        ))}
                      </div>
                    </div>
                  )}
                </Field>
              )}

              <Field label={t('rm.form.channels')} name="notify" hint={!dated ? t('rm.form.channelsUndated') : undefined}>
                {({ labelId }) => (
                  <div role="group" aria-labelledby={labelId} className="flex flex-wrap gap-x-6 gap-y-2">
                    <label className="inline-flex min-h-10 items-center gap-2 text-sm">
                      <Switch checked={form.notify_mail} onCheckedChange={(v) => set({ notify_mail: !!v })} data-slot="rm-f-mail" />
                      <Mail aria-hidden="true" className="size-4 text-muted-foreground" />{t('rm.form.mail')}
                    </label>
                    <label className="inline-flex min-h-10 items-center gap-2 text-sm">
                      <Switch checked={form.notify_push} onCheckedChange={(v) => set({ notify_push: !!v })} data-slot="rm-f-push" />
                      <Bell aria-hidden="true" className="size-4 text-muted-foreground" />{t('rm.form.push')}
                    </label>
                  </div>
                )}
              </Field>

              {form.owner_type === 'TEAM' && (
                <Field label={t('rm.form.responsible')} name="responsible_user_id" error={errorText('responsible_user_id')}
                  hint={t('rm.form.responsibleHint')}>
                  {({ id, describedBy, invalid }) => (
                    <div className="flex min-w-0 flex-col gap-1.5">
                      <SearchableSelect id={id} wrapLabels ariaDescribedBy={describedBy} ariaInvalid={invalid}
                        value={form.responsible_user_id} disabled={!form.team_id || members.state === 'loading'}
                        placeholder={members.state === 'loading' ? t('rm.form.respLoading') : t('rm.form.respNone')}
                        onChange={(v) => set({ responsible_user_id: String(v || '') })} options={memberOptions} />
                      {members.state === 'failed' && (
                        <p className="flex flex-wrap items-center gap-2 text-xs text-destructive" data-slot="rm-f-members-failed">
                          {t('rm.form.membersFailed')}
                          <Button type="button" size="sm" variant="ghost" className="h-auto min-h-8 px-2 pointer-coarse:min-h-10"
                            onClick={() => loadMembers(form.team_id)}>{t('rm.retry')}</Button>
                        </p>
                      )}
                      {members.state === 'unsupported' && (
                        <p className="text-xs text-muted-foreground" data-slot="rm-f-members-unsupported">{t('rm.form.membersUnsupported')}</p>
                      )}
                      {members.state === 'unavailable' && (
                        <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-f-members-unavailable">{t('rm.form.membersUnavailable')}</p>
                      )}
                    </div>
                  )}
                </Field>
              )}

              <div className="grid min-w-0 gap-x-4 sm:grid-cols-2">
                <Field label={t('rm.form.priority')} name="priority" error={errorText('priority')}>
                  {({ labelId }) => (
                    <div role="group" aria-labelledby={labelId}>
                      <SegmentedControl value={form.priority} ariaLabel={t('rm.form.priority')} itemClassName="flex-1 max-sm:h-10"
                        onChange={(v) => set({ priority: v })}
                        options={PRIORITIES.map((p) => ({ value: p, label: t(`rm.prio.${p}`) }))} />
                    </div>
                  )}
                </Field>
                <Field label={t('rm.form.flagged')} name="flagged" hint={t('rm.form.flaggedHint')}>
                  {() => (
                    <label className="inline-flex min-h-10 items-center gap-2 text-sm">
                      <Switch checked={form.flagged} onCheckedChange={(v) => set({ flagged: !!v })} data-slot="rm-f-flag" />
                      <Flag aria-hidden="true" className={cn('size-4', form.flagged ? 'fill-current text-orange-600 dark:text-orange-400' : 'text-muted-foreground')} />
                      {t('rm.flagged')}
                    </label>
                  )}
                </Field>
              </div>

              <Field label={t('rm.form.tags')} name="tags" error={errorText('tags')} hint={t('rm.form.tagsHint', limits.max_tags, limits.max_tag_len)}>
                {() => (
                  <div data-slot="rm-f-tags">
                    <TagInput value={form.tags} onChange={(v) => set({ tags: tagList(v).join(', ') })}
                      suggestions={tagSuggestions} inputClassName="pointer-coarse:h-10" />
                  </div>
                )}
              </Field>

              <Field label={t('rm.form.notes')} name="notes" error={errorText('notes')}>
                {({ id, describedBy, invalid }) => (
                  <Textarea id={id} value={form.notes} rows={4} aria-describedby={describedBy} aria-invalid={invalid}
                    data-slot="rm-f-notes" onChange={(e) => set({ notes: e.target.value })} />
                )}
              </Field>

              <Field label={t('rm.form.url')} name="url" error={errorText('url')} hint={t('rm.form.urlHint')}>
                {({ id, describedBy, invalid }) => (
                  <Input id={id} type="url" inputMode="url" value={form.url} placeholder="https://"
                    aria-describedby={describedBy} aria-invalid={invalid} data-slot="rm-f-url"
                    onChange={(e) => set({ url: e.target.value })} />
                )}
              </Field>

              <Field label={subs.length ? t('rm.form.subtasksCount', subsDone, subs.length) : t('rm.form.subtasks')}
                name="subtasks" error={errorText('subtasks')} hint={t('rm.form.subtasksHint')}>
                {({ labelId }) => (
                  <div role="group" aria-labelledby={labelId} className="flex min-w-0 flex-col gap-2" data-slot="rm-f-subtasks">
                    {subs.length > 0 && (
                      <ul className="flex min-w-0 flex-col gap-1.5">
                        {subs.map((s, i) => (
                          <li key={s.key} className="flex min-w-0 items-center gap-2" data-slot="rm-f-subtask" data-done={s.done ? 'true' : 'false'}>
                            <Checkbox checked={s.done} aria-label={t('rm.form.subtaskDone', s.title || i + 1)}
                              onCheckedChange={(v) => updateSub(s.key, { done: v === true })} data-slot="rm-f-subtask-check"
                              className="pointer-coarse:after:-inset-[13px]" />
                            <Input value={s.title} aria-label={t('rm.form.subtaskTitle', i + 1)}
                              className={cn('min-w-0 flex-1', s.done && 'text-muted-foreground line-through')}
                              onChange={(e) => updateSub(s.key, { title: e.target.value })} />
                            <Button type="button" size="icon" variant="ghost" aria-label={t('rm.form.subtaskRemove', s.title || i + 1)}
                              onClick={() => removeSub(s.key)} data-slot="rm-f-subtask-remove">
                              <X aria-hidden="true" />
                            </Button>
                          </li>
                        ))}
                      </ul>
                    )}
                    {!readOnly && (
                      <div className="flex min-w-0 gap-2">
                        <Input value={subDraft} placeholder={t('rm.form.subtaskPlaceholder')} aria-label={t('rm.form.subtaskNew')}
                          data-slot="rm-f-subtask-new" className="min-w-0 flex-1"
                          onChange={(e) => setSubDraft(e.target.value)}
                          onKeyDown={(e) => { if (e.key === 'Enter' && !e.nativeEvent.isComposing) { e.preventDefault(); addSub() } }} />
                        <Button type="button" variant="outline" onClick={addSub} disabled={!subDraft.trim()} data-slot="rm-f-subtask-add">
                          <Plus aria-hidden="true" />{t('rm.form.subtaskAdd')}
                        </Button>
                      </div>
                    )}
                    {subs.length > 0 && subsDone === subs.length && (
                      <p className="text-xs text-muted-foreground" data-slot="rm-f-subtasks-all">{t('rm.form.subtasksAllDone')}</p>
                    )}
                  </div>
                )}
              </Field>
            </fieldset>

            <section className="mb-3.5 flex min-w-0 flex-col gap-2" aria-labelledby="rm-dlg-images-h" data-slot="rm-dlg-images">
              <h3 id="rm-dlg-images-h" className="text-sm font-semibold">{t('rm.form.images')}</h3>
              {editing && detail
                ? <ReminderImages reminder={detail} editable={!readOnly} maxImages={limits.max_images}
                    onChange={(images) => { setDetail((d) => ({ ...d, images, image_count: images.length })); onChanged?.() }} />
                : <p className="text-sm text-muted-foreground" data-slot="rm-dlg-images-new">{t('rm.form.imagesAfterSave')}</p>}
              {editing && detail && !readOnly && (detail.images || []).length === 0 && <CaptureStopNotice />}
            </section>

            {editing && Array.isArray(detail?.completions) && detail.completions.length > 0 && (
              <section className="mb-3.5 flex min-w-0 flex-col gap-2" data-slot="rm-dlg-completions">
                <h3 className="text-sm font-semibold">{t('rm.form.completions')}</h3>
                <ul className="flex min-w-0 flex-col gap-1.5">
                  {detail.completions.map((c, i) => (
                    <li key={`${c.target_date}-${i}`} className="flex min-w-0 flex-wrap items-start gap-x-2 gap-y-0.5 text-sm">
                      <CheckCircle2 aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-success" />
                      <span className="font-medium">{c.target_date ? dayText(c.target_date, lang, { withYear: true }) : t('rm.due.none')}</span>
                      <span className="text-muted-foreground [overflow-wrap:anywhere]">{t('rm.form.completionBy', c.done_by_name || '—')}</span>
                      {c.note && <span className="basis-full text-muted-foreground [overflow-wrap:anywhere]">{c.note}</span>}
                    </li>
                  ))}
                </ul>
              </section>
            )}

            {editing && detail && (
              <p className="flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-dlg-meta">
                {detail.created_by_name && <span>{t('rm.form.createdBy', detail.created_by_name)}</span>}
                {detail.updated_by_name && <span>{t('rm.form.updatedBy', detail.updated_by_name)}</span>}
                {detail.status === 'DONE' && <Badge variant="outline">{t('rm.state.done')}</Badge>}
              </p>
            )}
          </>
        )}
      </div>
    </ModalShell>
  )
}
