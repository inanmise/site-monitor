import { useState, useEffect, useCallback, useMemo, useRef, lazy, Suspense } from 'react'
import { sortMonitorsDefault } from '../utils/monitorSort.js'
import { freshestRow, mergeSavedRow, reloadAndSyncDetail } from '../utils/monitorDetailSync.js'
import { formatPercent } from '../i18n/dateLocale.js'
import { api, formatDateSec } from '../api/client'
import { useT } from '../i18n/index.jsx'
import AlertBanner from './ui/AlertBanner.jsx'
import { useVisibleInterval } from '../hooks/useVisibleInterval'
import { useToast } from './ui/Toast.jsx'
import { useFormErrors } from '../hooks/useFormErrors.js'
import { useDialog } from './ui/Dialog.jsx'
import MonitorHowBox from './ui/MonitorHowBox.jsx'
import MonitorPageHeader from './monitoring/MonitorPageHeader.jsx'
import { MonitorPageBody, MonitorViewSwitch, useMonitorAlarmsView } from './monitoring/alarms/MonitorAlarms.jsx'
import SearchableSelect from './ui/SearchableSelect.jsx'
import TagInput from './ui/TagInput.jsx'
import NotifyChannels from './ui/NotifyChannels.jsx'
import ScheduleEditor from './dbquery/ScheduleEditor.jsx'
import { durationText as schedDurationText, intervalProblem, windowProblems } from './dbquery/scheduleModel.js'
import { DEFAULT_SCHEDULE, SCHEDULE_KEYS, changedFieldGroups, durationText, scheduleFromRow, serverFieldErrors } from './dbquery/dbqueryPageModel.js'
import { HeartPulse, Trash2, LayoutDashboard, CheckCircle2, TriangleAlert, Siren, BellDot, PauseCircle, Copy, KeyRound, Info, Zap, FileUp } from 'lucide-react'
import { duplicateName } from '../utils/duplicateName.js'
import { usePagination } from '../hooks/usePagination.js'
import { useUrlQuerySync, readUrlParam, readUrlInt, readSearchParam } from '../hooks/useUrlQuerySync.js'
import { useTeamOptions } from '../hooks/useTeamOptions.js'
import CopyLinkButton from './ui/CopyLinkButton.jsx'
import MonitorModalActions from './ui/MonitorModalActions.jsx'
import PaginationBar from './ui/PaginationBar.jsx'
import AlertHistory from './admin/AlertHistory.jsx'
import { alertTypesFor } from '../utils/monitorAlertTypes.js'
import CheckHistoryTab from './history/CheckHistoryTab.jsx'
import { LoadingBlock } from './ui/Progress.jsx'
import MonitorEmptyState from './monitoring/MonitorEmptyState.jsx'
import MonitorStatsSection from './MonitorStatsSection.jsx'
import { matchesTeamAndGroup, monitorUrlState, matchesTag, tagNamesOf, matchesGroupOrTagText, matchesSearchText } from '../utils/monitorFilters.js'
import { markMonitorDeleted, monitorKind, useWithoutDeleted } from '../utils/recentlyDeleted.js'
import BulkActionBar from './ui/BulkActionBar.jsx'
import NocNotifyField from './noc/forms/NocNotifyField.jsx'
import { useNocSaveConfirm } from './noc/forms/useNocSaveConfirm.jsx'
import { nocIdsFrom, nocGroupIdsBody } from './noc/forms/nocFormModel.js'
import { useSparklines, useSla } from '../hooks/useSparklines.js'
import MonitorCardActions from './MonitorCardActions.jsx'
import { useMonitorDeepLink } from '../hooks/useMonitorDeepLink.js'
import ChangeNoteField from './history/ChangeNoteField.jsx'
import { formTeamSelect, routingLockOf, useMonitorTeamPick, withRoutingDefaults } from '../hooks/useMonitorTeamPick.js'
import { useMonitorResume } from '../hooks/useMonitorResume.js'
import { usePauseChanged } from './monitoring/pause/usePausePlan.js'
import { useCardDensity } from '../hooks/useCardDensity.js'
import CardDensityToggle from './ui/CardDensityToggle.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Input } from '@/components/shadcn/input'
import { TabsContent } from '@/components/shadcn/tabs'
import { MonitorStatusBadge, CARD_CHECK } from './monitoring/MonitorCard.jsx'
import { MonitorDetailModal, DetailDivider, DetailSummary, DetailTabs, useDeepLinkTab } from './monitoring/MonitorDetail.jsx'
import {
  MonitorFormModal, FormNoTeamAlert, FormGrid, FormField, CheckField, FormSection,
} from './monitoring/MonitorForm.jsx'
import { MON_ACT, MON_ACT_TONE } from './ui/CheckRunning.jsx'
import { relativeTime } from './admin/audit/auditFormat.js'
import { cn } from '@/lib/utils'
import { useCardHandlers } from '../hooks/useCardHandlers.js'
import HeartbeatMonitorCard, { ProblemNote, RejectedNote, ScheduleLine } from './heartbeat/HeartbeatMonitorCard.jsx'
import HeartbeatKeyRevealDialog from './heartbeat/HeartbeatKeyRevealDialog.jsx'
import HeartbeatRotateKeyDialog from './heartbeat/HeartbeatRotateKeyDialog.jsx'
import HeartbeatConnectionTab from './heartbeat/HeartbeatConnectionTab.jsx'
import HeartbeatTimeline from './heartbeat/HeartbeatTimeline.jsx'
import {
  AllowedSourcesSection, GraceRuntimeSection, PurposeField, heartbeatFieldProblems, minutesToSeconds, secondsToMinutes,
} from './heartbeat/HeartbeatFormSections.jsx'
import {
  DEFAULT_INTERVAL, GRACE_DEFAULT, MIN_INTERVAL, NAME_MAX, STATES, extractKeyResponse, formFieldOf, graceProblem, hasDuration,
  isGracePreset, normalizeRow, normalizeRows, parseSources, signalLabelKey, signalReasonKey, sourcesToCsv,
  stateLabelKey, stateOf, statusKey,
} from './heartbeat/heartbeatModel.js'
import HeartbeatGuideButton from './heartbeat/HeartbeatGuideButton.jsx'
const ResponseTimeChart = lazy(() => import('./ResponseTimeChart.jsx'))
const MonitorNotes = lazy(() => import('./MonitorNotes.jsx'))
const ChangeHistoryTab = lazy(() => import('./history/ChangeHistoryTab.jsx'))
// H1 (2026-12-25): hızlı kurulum sihirbazı + crontab içe aktarımı — yalnız açılınca yüklenir
const HeartbeatQuickSetup = lazy(() => import('./heartbeat/quick/HeartbeatQuickSetup.jsx'))
const CrontabImportDialog = lazy(() => import('./heartbeat/quick/CrontabImportDialog.jsx'))

/**
 * NABIZ İZLEME sayfası (12. izleme türü, 2026-11-26) — PASİF tür: zamanlanmış işler (cron, Windows görev zamanlayıcısı,
 * toplu iş) iş bitince SiteMonitor'e sinyal gönderir; beklenen anda (+ tolerans) sinyal gelmezse Gecikti, iş `/fail`
 * gönderirse Başarısız, `/start` sonrası en uzun çalışma süresinde bitmezse Süre aşımı alarmı açılır.
 *
 * <p>Pasif tür olduğu için "Şimdi kontrol et" / toplu kontrol / form "Test" YOK (çalıştırılacak bir şey yok). Anahtar yalnız
 * oluşturma / yenileme yanıtında BİR KEZ gelir: bu sayfa onu bir `ref`te tutar, açılış penceresi kapanınca ref boşalır
 * (durum ağacında, depoda, taslakta, URL'de, tostta YOK). Başka her yerde yer tutucu `$SM_HEARTBEAT_KEY` görünür.
 *
 * <p>Gövde anahtarları: standart alanlar diğer türlerle aynı camelCase (paylaşılan arka uç yardımcıları ve BulkActionBar bu
 * adları okur), türe özgü alanlar snake_case (`schedule_mode`, `interval_seconds`, `cron_expression`, `windows`,
 * `blackouts`, `skip_holidays`, `skip_dates`, `grace_seconds`, `max_runtime_seconds`, `allowed_sources`, `purpose`,
 * `generate_key`). Düzenlemede YALNIZ değişen alan kümeleri gönderilir.
 *
 * <p>Test kancaları: `hbm-ingest-silent`, `hbm-rotate-open`, `hbm-form-key-note`, `hbm-history-detail`, `hbm-guide-open`
 * (başlıktaki "Nasıl kullanılır?" — alarm görünümünde de), `hbm-empty-guide`, `hbm-form-guide`.
 */

/** Liste yoklaması (sn) — 30 sn: sinyal tabanlı tür, kart "son sinyal" bilgisi tazelensin. */
const REFRESH_INTERVAL = 30
// Ayrıntı penceresinin sessiz tazelemesi (ms). Liste bu aralıktan (eksi pay) yeni yüklendiyse uç yeniden çağrılmaz.
const DETAIL_REFRESH_MS = 30_000
const LIST_FRESH_SLACK_MS = 1_000

/** Düzenlemede birlikte gönderilen alan kümeleri (biri değişince hepsi) — sunucu kümeyi bütün olarak doğrular. */
const HB_GROUPS = Object.freeze([
  ['teamId', 'groupName'],
  ['nocNotify', 'nocGroupIds'],
  ['notifyEmail', 'notifyWebhook', 'alertLevel', 'notificationGroupId'],
  [...SCHEDULE_KEYS],
  ['grace_seconds', 'max_runtime_seconds', 'min_runtime_seconds'],
])

const SCHEDULE_ERROR_KEYS = ['schedule', 'schedule_mode', 'interval_seconds', 'cron_expression', 'windows', 'blackouts', 'skip_dates']

const emptyForm = {
  name: '', groupName: '', tags: '', notificationGroupId: '', nocNotify: false, nocGroupIds: [], teamId: '',
  notifyEmail: true, alertLevel: 'WARNING', notifyWebhook: true, active: true,
  purpose: '',
  schedule: { ...DEFAULT_SCHEDULE, interval_seconds: DEFAULT_INTERVAL },
  graceSeconds: GRACE_DEFAULT, graceCustom: false,
  runtimeEnabled: false, runtimeMinutes: '',
  minRuntimeEnabled: false, minRuntimeSeconds: '',
  allowedSources: '',
}

/** Satır (snake_case) → form. Düzenle ve Kopyala AYNI eşlemeyi kullanır → alan kaçmaz. Anahtar satırda YOK. */
function formFrom(m) {
  const sched = scheduleFromRow(m)
  if (!(Number(m?.interval_seconds) > 0)) sched.interval_seconds = DEFAULT_INTERVAL
  const grace = Number(m?.grace_seconds)
  const graceSeconds = Number.isFinite(grace) && grace > 0 ? grace : GRACE_DEFAULT
  const runtime = Number(m?.max_runtime_seconds)
  const minRun = Number(m?.min_runtime_seconds)
  const minOn = m?.min_runtime_seconds != null && Number.isFinite(minRun) && minRun > 0
  return {
    name: m.name || '', groupName: m.group_name || '', tags: m.tags || '',
    notificationGroupId: m.notification_group_id != null ? String(m.notification_group_id) : '', nocNotify: !!m.noc_notify, nocGroupIds: nocIdsFrom(m.noc_group_ids),
    teamId: m.team_id != null ? String(m.team_id) : '',
    notifyEmail: m.notify_email !== false, alertLevel: m.alert_level || 'WARNING', notifyWebhook: m.notify_webhook !== false,
    active: m.active !== false,
    purpose: m.purpose || '',
    schedule: sched,
    graceSeconds, graceCustom: !isGracePreset(graceSeconds),
    runtimeEnabled: Number.isFinite(runtime) && runtime > 0,
    runtimeMinutes: secondsToMinutes(runtime),
    minRuntimeEnabled: minOn, minRuntimeSeconds: minOn ? minRun : '',
    allowedSources: sourcesToCsv(m.allowed_sources),
  }
}

/** Form → istek gövdesi (standart alanlar camelCase, türe özgü alanlar snake_case). */
function payloadFromForm(form) {
  return {
    name: form.name.trim(), active: form.active,
    teamId: form.teamId === '' || form.teamId == null ? null : Number(form.teamId),
    groupName: form.groupName?.trim() || null, tags: form.tags?.trim() || null,
    // Boş = takım varsayılanı -> takım adresi (zincirin kalanı).
    notificationGroupId: form.notificationGroupId === '' || form.notificationGroupId == null ? null : Number(form.notificationGroupId),
    nocNotify: !!form.nocNotify, nocGroupIds: nocGroupIdsBody(form.nocGroupIds),   // 7/24 izleme ekibi
    alertLevel: form.alertLevel || 'WARNING', notifyEmail: form.notifyEmail, notifyWebhook: form.notifyWebhook,
    purpose: form.purpose.trim() || null,
    ...form.schedule,
    grace_seconds: form.graceSeconds === '' || form.graceSeconds == null ? null : Number(form.graceSeconds),
    max_runtime_seconds: form.runtimeEnabled ? minutesToSeconds(form.runtimeMinutes) : null,
    // "Çok kısa bitti" (varsayılan kapalı = null): kapalıyken null gider — düzenlemede kümesi değişmedikçe hiç gönderilmez
    min_runtime_seconds: form.minRuntimeEnabled && form.minRuntimeSeconds !== '' && form.minRuntimeSeconds != null
      ? Number(form.minRuntimeSeconds) : null,
    allowed_sources: parseSources(form.allowedSources),
  }
}

/** Zamanlama: istemcide söylenebilen hatalar (sunucu asıl doğrulayıcı) — cron boş / aralık tabanı / eksik pencere. */
function scheduleErrorMap(schedule, t) {
  const s = schedule || DEFAULT_SCHEDULE
  const out = {}
  if (s.schedule_mode === 'CRON') {
    if (!String(s.cron_expression || '').trim()) out.cron_expression = t('scripted.f.cronRequired')
  } else {
    const p = intervalProblem(s.interval_seconds, MIN_INTERVAL)
    if (p) out.interval_seconds = t(`dbq.sched.v.${p}`, schedDurationText(MIN_INTERVAL, t))
  }
  for (const kind of ['windows', 'blackouts']) {
    for (const w of Array.isArray(s[kind]) ? s[kind] : []) {
      const p = windowProblems(w)
      const code = p.days || p.from || p.to
      if (code) { out[kind] = t(`dbq.sched.v.${code}`); break }
    }
  }
  return out
}

/** Geçmiş satırının tonu: başarısız / kaçırıldı / süre aşımı kırmızı, geç sarı, başlama nötr, zamanında yeşil. */
function signalTone(c) {
  if (c?.ok === false || c?.signal === 'FAIL' || c?.signal === 'MISSED' || c?.signal === 'OVERRUN') return 'text-destructive'
  if (c?.late === true) return 'text-amber-700 dark:text-amber-400'
  if (c?.signal === 'SUCCESS') return 'text-success'
  return 'text-muted-foreground'
}

/** Varsayılan takım listesi KARARLI (prop verilmezse her çizimde yeni `[]` kart ızgarası belleğini bozardı). */
const NO_TEAMS = Object.freeze([])
export default function HeartbeatMonitorPage({ systemRole, teamId, teamName, myTeams = NO_TEAMS, globalAdmin = false }) {
  const t = useT()
  const alarmsView = useMonitorAlarmsView('heartbeat')   // İzlemeler | Alarmlar görünümü
  const toast = useToast()
  const { showConfirm } = useDialog()
  const isAdmin = systemRole === 'ADMIN'
  const isTeamAdmin = systemRole === 'TEAM_ADMIN'
  const canWrite = isAdmin || isTeamAdmin || systemRole === 'USER'
  const [teams, setTeams] = useState([])   // hook'tan ÖNCE tanımlı olmalı (TDZ)
  const { canPickTeam, pickTeams, isOwnTeam, defaultTeamId, defaultTeamName, teamless } = useMonitorTeamPick({ isAdmin, adminTeams: teams, myTeams, teamId, teamName })
  const canManageRow = (m) => (typeof m?.can_edit === 'boolean' ? m.can_edit : (isAdmin || isOwnTeam(m)))
  const canDeleteRow = (m) => (typeof m?.can_delete === 'boolean' ? m.can_delete : (isAdmin || (isTeamAdmin && isOwnTeam(m))))
  // Anahtar oluştur / yenile YALNIZ sunucunun bayrağıyla (izlemenin kendi takımı — paylaşım / 7/24 yenileyemez)
  const canRotateRow = (m) => m?.can_rotate_key === true
  const [bulkSel, setBulkSel] = useState(() => new Set())
  const toggleBulk = (id) => setBulkSel((s) => { const n = new Set(s); if (n.has(id)) n.delete(id); else n.add(id); return n })

  const sparks = useSparklines('heartbeat')   // kart şeridi: saatlik sinyal kovaları
  const sla = useSla('heartbeat')             // 30 günlük zamanında sinyal oranı
  const [density, setDensity] = useCardDensity('heartbeat')
  const [rawMonitors, setMonitors] = useState([])
  const monitors = useWithoutDeleted(monitorKind('heartbeat'), rawMonitors)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState(null)
  // Sinyal alımı sessiz (sunucu: hiçbir işten uzun süredir sinyal gelmiyor — giriş yolu kopmuş olabilir)
  const [ingestSilent, setIngestSilent] = useState(null)
  const [selected, setSelected] = useState(null)
  const [summary, setSummary] = useState({ total: 0, fail: 0 })
  const [modal, setModal] = useState(null)
  const fe = useFormErrors(modal)
  const [changeNote, setChangeNote] = useState('')
  const [dupSource, setDupSource] = useState(null)
  const [form, setForm] = useState(emptyForm)
  const initialBodyRef = useRef(null)   // açılıştaki gövde — "kaydedilmemiş değişiklik" onayı
  const [quickOpen, setQuickOpen] = useState(false)       // H1: "Hızlı kur" sihirbazı
  const [crontabOpen, setCrontabOpen] = useState(false)   // H1: crontab'dan içe aktarım
  const selectedTeamLabel = canPickTeam
    ? (pickTeams.find(tm => String(tm.id) === String(form.teamId))?.name || t('app.noTeam'))
    : (defaultTeamName || t('app.noTeam'))
  const [teamGroups, setTeamGroups] = useState([])
  const [teamTags, setTeamTags] = useState([])
  const [defaults, setDefaults] = useState(null)
  const [saving, setSaving] = useState(false)
  const [deleting, setDeleting] = useState(null)
  const [search, setSearch] = useState(readSearchParam)
  const [teamFilter, setTeamFilter] = useState(() => readUrlParam('team', 'all'))
  const [groupFilter, setGroupFilter] = useState(() => readUrlParam('group', 'all'))
  const [tagFilter, setTagFilter] = useState(() => readUrlParam('tag', 'all'))
  const [stateFilter, setStateFilter] = useState(() => {
    const v = readUrlParam('hbs', 'all')
    return v === 'all' || STATES.includes(v) ? v : 'all'
  })
  const [statFilter, setStatFilter] = useState(() => { const v = readUrlParam('stat', null); return v === 'total' ? null : v })
  const [statsVisible, setStatsVisible] = useState(() => statFilter != null)
  const [loadNonce, setLoadNonce] = useState(0)
  const [detailTab, setDetailTab] = useState('control')
  const deepLinkTab = useDeepLinkTab()
  const [histReload, setHistReload] = useState(0)

  // ── Anahtar: YALNIZ ref'te. Açılış penceresi kapanınca ve sayfa kapanınca boşalır. ──
  const keyRef = useRef(null)
  const [reveal, setReveal] = useState(null)   // { name, pingUrl, kind, prevExpiresAt } — anahtarın KENDİSİ burada değil
  const [rotateFor, setRotateFor] = useState(null)   // anahtar oluştur / yenile onay penceresinin satırı
  useEffect(() => () => { keyRef.current = null }, [])
  const showKey = useCallback((out, row, kind) => {
    if (!out?.key) return
    keyRef.current = out.key
    setReveal({ name: row?.name || '', pingUrl: row?.ping_url || '', kind, prevExpiresAt: out.prevExpiresAt || null })
  }, [])
  const closeReveal = useCallback(() => { keyRef.current = null; setReveal(null) }, [])

  useEffect(() => {
    if (!modal || form.teamId === '' || form.teamId == null) { setTeamGroups([]); setTeamTags([]); return }
    let alive = true
    api.monitoring.listGroups(form.teamId, 'heartbeat').then(r => { if (alive && r?.success) setTeamGroups(r.data || []) })
    api.monitoring.listTags(form.teamId).then(r => { if (alive) setTeamTags(r?.success ? (r.data || []) : []) }).catch(() => { if (alive) setTeamTags([]) })
    return () => { alive = false }
  }, [modal, form.teamId])

  // Liste yüklemesi sıra damgalı: yoklama kaydetmeden önce başlayıp sonra dönerse eski liste yeniyi ezmesin.
  const loadSeqRef = useRef(0)
  const load = useCallback(async () => {
    const my = ++loadSeqRef.current
    try {
      const res = await api.monitoring.getHeartbeatMonitors()
      if (my !== loadSeqRef.current) return undefined
      if (res?.success && Array.isArray(res.data)) {
        const rows = normalizeRows(res.data)
        setMonitors(rows); setLoadError(null)
        setIngestSilent(res.ingest_silent === true ? { since: res.ingest_silent_since || null } : null)
        return rows
      }
      setLoadError(res?.error || t('hbm.page.loadFailed'))
    } catch (e) {
      if (my === loadSeqRef.current) setLoadError(e?.message || t('hbm.page.loadFailed'))
    } finally {
      if (my === loadSeqRef.current) { setLoading(false); setLoadNonce((n) => n + 1) }
    }
    return undefined
  }, [t])
  const { resume, isResuming } = useMonitorResume(api.monitoring.updateHeartbeatMonitor, (r) => {
    load(); setMonitors((prev) => prev.map((x) => (x.id === r.id ? { ...x, active: true } : x)))
    setSelected((cur) => (cur && cur.id === r.id ? { ...cur, active: true } : cur))
  })
  // Süreli duraklatma (İ2 §7): karttan / pencereden duraklatılınca ya da planı değişince liste ve açık pencerenin kopyası
  usePauseChanged('heartbeat', (id, active) => {
    load(); setMonitors((prev) => prev.map((x) => (x.id === id ? { ...x, active } : x)))
    setSelected((cur) => (cur && cur.id === id ? { ...cur, active } : cur))
  })
  // Liste yoklaması + açık ayrıntının kopyası TEK yanıttan; pencere tazelemesi liste son 30 sn içinde yüklendiyse çağırmaz.
  const listSyncedAtRef = useRef(0)
  const loadAndSync = useCallback(async () => {
    const rows = await load()
    if (Array.isArray(rows)) {
      listSyncedAtRef.current = Date.now()
      setSelected((prev) => (prev ? (rows.find((x) => x.id === prev.id) ?? prev) : prev))
    }
    return rows
  }, [load])
  useVisibleInterval(loadAndSync, REFRESH_INTERVAL * 1000)

  useEffect(() => {
    if (!isAdmin) return
    api.admin.getTeams().then(r => { if (r?.success) setTeams(r.data || []) })
  }, [isAdmin])

  useEffect(() => {
    api.monitoring.monitorDefaults?.()?.then(r => { if (r?.success) setDefaults(r.data?.heartbeat || null) })
  }, [])

  useMonitorDeepLink(monitors, openDetail, {
    loaded: !loading && !loadError, onNotFound: () => toast.error(t('deepLink.notFound')),
    onEdit: openEdit, canEdit: canManageRow, nocType: 'HEARTBEAT',
  })

  function openDetail(m) { setSelected(m); setSummary({ total: 0, fail: 0 }); setDetailTab(deepLinkTab()) }
  function closeDetail() { setSelected(null) }
  async function refreshModal() {
    if (!selected) return
    if (Date.now() - listSyncedAtRef.current >= DETAIL_REFRESH_MS - LIST_FRESH_SLACK_MS) await loadAndSync()
  }
  useVisibleInterval(() => { if (selected) refreshModal() }, selected ? DETAIL_REFRESH_MS : 0, false)

  const routingLock = routingLockOf(modal, form.teamId, pickTeams)
  const nocConfirm = useNocSaveConfirm()   // kayıtta 7/24 onayı
  useEffect(() => { if (modal === 'new' && routingLock) setForm(f => withRoutingDefaults(f)) }, [modal, routingLock])

  function newForm() {
    return {
      ...emptyForm, teamId: isAdmin ? '' : (defaultTeamId != null ? String(defaultTeamId) : ''),
      schedule: { ...DEFAULT_SCHEDULE, interval_seconds: Number(defaults?.intervalSeconds) > 0 ? Number(defaults.intervalSeconds) : DEFAULT_INTERVAL },
      graceSeconds: Number(defaults?.graceSeconds) > 0 ? Number(defaults.graceSeconds) : GRACE_DEFAULT,
    }
  }
  function openNew() {
    setDupSource(null)
    const f = newForm()
    setForm(f); initialBodyRef.current = JSON.stringify(payloadFromForm(f))
    setChangeNote('')
    setModal('new')
  }
  /**
   * Sihirbazın "Gelişmiş görünüm"ü: uzun form sihirbazın değerleriyle açılır (hiçbir şey kaybolmaz). Kirli karşılaştırması
   * boş yeni formla yapılır — kapatırken sihirbazda girilenler için de onay sorulur.
   */
  function openNewWith(longForm) {
    setQuickOpen(false)
    setDupSource(null)
    setForm({ ...newForm(), ...(longForm || {}) })
    initialBodyRef.current = JSON.stringify(payloadFromForm(newForm()))
    setChangeNote('')
    setModal('new')
  }
  function openEdit(row) {
    // Güncel satır: detay kopyası bayat olabilir — form ondan kurulursa kayıt eski değerleri sessizce geri yazar.
    const m = freshestRow(row, monitors)
    setDupSource(null)
    const f = formFrom(m)
    setForm(f); initialBodyRef.current = JSON.stringify(payloadFromForm(f))
    setChangeNote('')
    setModal(m)
  }
  /** Kopyala: kaynağın kopyası YENİ kayıt modunda; ad "(Kopya)" sonekli. Anahtar kopyalanmaz (yenisi üretilir). */
  function openDuplicate(m) {
    setDupSource(m)
    const f = { ...formFrom(m), name: duplicateName(m.name) }
    setForm(f); initialBodyRef.current = JSON.stringify(payloadFromForm(f))
    setChangeNote('')
    setModal('new')
  }
  function closeEditNow() { setModal(null); setDupSource(null); setChangeNote(''); initialBodyRef.current = null }
  async function closeEdit() {
    const dirty = initialBodyRef.current != null && JSON.stringify(payloadFromForm(form)) !== initialBodyRef.current
    if (dirty && !saving) {
      const ok = await showConfirm({
        title: t('dbq.form.discardTitle'), message: t('dbq.form.discardMsg'),
        confirmText: t('dbq.form.discard'), cancelText: t('dbq.form.keepEditing'), variant: 'danger',
      })
      if (!ok) return
    }
    closeEditNow()
  }

  function onScheduleChange(patch) {
    setForm(f => ({ ...f, schedule: { ...f.schedule, ...(patch || {}) } }))
    for (const k of SCHEDULE_ERROR_KEYS) fe.clear(k)
  }

  /** Sunucu alan hataları alanın altında (`allowed_sources[2]` → kaynak listesi); alan yoksa tost. */
  function applyServerErrors(res) {
    const { fields } = serverFieldErrors(res)
    if (fields) {
      const mapped = {}
      for (const [k, v] of Object.entries(fields)) { const f = formFieldOf(k); if (!mapped[f]) mapped[f] = v }
      fe.check(mapped)
      return
    }
    toast.error(res?.error || t('hbm.page.saveFailed'))
  }

  async function save() {
    if (fe.check({
      name: (!form.name.trim() && t('mon.fieldRequired')) || (form.name.trim().length > NAME_MAX && t('hbm.form.nameTooLong', NAME_MAX)),
      team_id: (form.teamId === '' || form.teamId == null) && t('mon.teamRequired'),
      group_name: !form.groupName?.trim() && t('mon.groupRequired'),
      tags: !form.tags?.trim() && t('mon.tagsRequired'),
      ...heartbeatFieldProblems(form, t),
      ...scheduleErrorMap(form.schedule, t),
    })) return
    const isNew = modal === 'new'
    // Düzenlemede YALNIZ değişen alan kümeleri (aynı izlemeyi açık tutan başkasının kaydı sessizce geri dönmesin).
    const bodyOf = (f) => {
      const full = payloadFromForm(f)
      const b = isNew ? { ...full, generate_key: true } : changedFieldGroups(full, payloadFromForm(formFrom(modal)), HB_GROUPS)
      if (changeNote.trim()) b.changeNote = changeNote.trim()
      return b
    }
    let body = bodyOf(form)
    // Kayıtta 7/24 onayı: 7/24 bildirimi kapalıysa sorulur; Vazgeç → form açık kalır.
    const noc = await nocConfirm.ask({ type: 'HEARTBEAT', monitorId: isNew ? null : modal?.id,
      nocNotify: form.nocNotify, locked: routingLock, groupIds: form.nocGroupIds })
    if (!noc) return
    if (noc.asked && noc.nocNotify) setForm((prev) => ({ ...prev, nocNotify: true }))
    if (noc.asked && noc.nocNotify) body = bodyOf(noc.apply(form))   // Evet: 7/24 açık
    if (!isNew && Object.keys(body).length === 0) { toast.info(t('dbq.form.noChanges')); closeEditNow(); return }
    setSaving(true)
    try {
      const res = isNew
        ? await api.monitoring.createHeartbeatMonitor(body)
        : await api.monitoring.updateHeartbeatMonitor(modal.id, body)
      if (!res?.success) { applyServerErrors(res); return }
      noc.done(res.data?.id)
      // Anahtar yanıttan ÇIKARILIR — satır state'e girmeden (normalizeRow `key`i düşürür) ve yalnız ref'e
      const out = isNew ? extractKeyResponse(res) : null
      const row = res.data && typeof res.data === 'object' ? normalizeRow(res.data) : null
      await load()
      setSelected((prev) => mergeSavedRow(prev, row))
      toast.success(t('hbm.saved'))
      closeEditNow()
      if (out?.key) showKey(out, out.row || row, 'created')
      else if (isNew && row && row.has_key !== true) toast.info(t('hbm.page.noKeyYet'))
    } catch (e) {
      toast.error(e?.message || t('hbm.page.saveFailed'))
    } finally {
      setSaving(false)
    }
  }

  /** Silme — KARTTAN / detaydan. Hedef her zaman AÇIK bir argümandır; onay ADIYLA, kalıcı olduğu söylenerek. */
  async function deleteMonitor(m) {
    if (!m || m === 'new') return
    const ok = await showConfirm({
      title: t('mon.deleteTitle'), message: t('mon.deleteMsg', m.name),
      confirmText: t('hbm.page.delete'), cancelText: t('hbm.page.cancel'), variant: 'danger',
    })
    if (!ok) return
    setDeleting(m.id)
    try {
      const res = await api.monitoring.deleteHeartbeatMonitor(m.id)
      if (!res?.success) { toast.error(res?.error || t('mon.deleteError')); return }
      markMonitorDeleted('heartbeat', m.id, res)
      setSelected((s) => (s?.id === m.id ? null : s))
      if (modal && modal !== 'new' && modal.id === m.id) closeEditNow()
      toast.success(t('hbm.page.deleted'))
      load()
    } catch (e) {
      toast.error(e?.message || t('mon.deleteError'))
    } finally {
      setDeleting(null)
    }
  }

  /** Anahtar oluştur / yenile penceresi (karttaki "Anahtar oluştur", detay başlığı, Bağlantı sekmesi). */
  function openRotate(m) { if (m && canRotateRow(m)) setRotateFor(m) }
  function onRotated(out) {
    const base = rotateFor
    setRotateFor(null)
    const row = out?.row ? normalizeRow(out.row) : null
    if (row) {
      setMonitors((prev) => prev.map((x) => (x.id === row.id ? row : x)))
      setSelected((cur) => (cur && cur.id === row.id ? row : cur))
    }
    showKey(out, row || base, base?.has_key === true ? 'rotated' : 'created')
    load()
  }
  function onConnChanged(row) {
    const r = normalizeRow(row)
    if (!r || r.id == null) return
    setMonitors((prev) => prev.map((x) => (x.id === r.id ? { ...x, ...r } : x)))
    setSelected((cur) => (cur && cur.id === r.id ? { ...cur, ...r } : cur))
  }

  // ── Süzgeçler ──
  const { teamOptions, hasTeamOptions } = useTeamOptions(monitors)
  const teamSelectOptions = useMemo(() => [...(isAdmin ? [{ value: '', label: t('ping.noTeam') }] : []),
    ...pickTeams.map(tm => ({ value: String(tm.id), label: tm.name }))], [isAdmin, pickTeams, t])
  const teamNameById = useMemo(() => Object.fromEntries(teams.map(tm => [tm.id, tm.name])), [teams])
  // H1 sihirbaz / crontab: yalnız KENDİ kapsamla yazılan takımlar (paylaşımla yazılan takımda nabız izlemesi oluşturulamaz —
  // sunucu 403; anahtar takımın kendisine aittir) ve mevcut adlar (ad benzersizliği istemcide de denetlenir).
  const quickTeamOptions = useMemo(
    () => pickTeams.filter(tm => !tm.grant).map(tm => ({ value: String(tm.id), label: tm.name })), [pickTeams])
  const existingNames = useMemo(() => rawMonitors.map(m => m?.name).filter(Boolean), [rawMonitors])
  const csvExtraItems = useMemo(() => (canWrite ? [{
    key: 'crontab', slot: 'hbm-crontab-import', icon: FileUp, label: t('hbm.ct.menu'), hint: t('hbm.ct.menuHint'),
    onSelect: () => setCrontabOpen(true),
  }] : undefined), [canWrite, t])
  const groupNames = useMemo(
    () => [...new Set(monitors.map(m => m.group_name).filter(Boolean))].sort((a, b) => a.localeCompare(b)), [monitors])
  const hasGroupOptions = groupNames.length > 0
  const tagNames = useMemo(() => tagNamesOf(monitors), [monitors])
  const hasTagOptions = tagNames.length > 0 || monitors.some(m => !(m.tags || '').trim())
  const tagFilterOptions = useMemo(() => [{ value: 'all', label: t('mon.allTags') },
    ...tagNames.map(x => ({ value: x, label: x })),
    ...(monitors.some(m => !(m.tags || '').trim()) ? [{ value: '__none__', label: t('mon.noTags') }] : [])],
    [tagNames, monitors, t])
  const groupFilterOptions = useMemo(() => [{ value: 'all', label: t('ping.allGroups') },
    ...groupNames.map(g => ({ value: g, label: g })),
    ...(monitors.some(m => !m.group_name) ? [{ value: '__none__', label: t('ping.noGroup') }] : [])],
    [groupNames, monitors, t])
  const stateFilterOptions = useMemo(() => [{ value: 'all', label: t('hbm.page.allStates') },
    ...STATES.map((s) => ({ value: s, label: t(`hbm.state.${s}`) }))], [t])
  const groupSelectOptions = useMemo(() => teamGroups.map(g => ({ value: g.name, label: g.name })), [teamGroups])
  // Satırın durum süzgeci kodu: duraklatılmış satır PAUSED (sunucu durumu ne derse desin)
  const stateKeyOf = (m) => (m?.active === false ? 'PAUSED' : stateOf(m))
  const scoped = useMemo(() => monitors.filter(m => {
    if (!matchesTeamAndGroup(m, teamFilter, groupFilter)) return false
    if (!matchesTag(m, tagFilter)) return false
    if (stateFilter !== 'all' && stateKeyOf(m) !== stateFilter) return false
    if (matchesGroupOrTagText(m, search)) return true
    if (!search.trim()) return true
    return matchesSearchText(search, [m.name, m.purpose])
  }), [monitors, teamFilter, groupFilter, tagFilter, stateFilter, search])
  const counts = useMemo(() => {
    const c = { total: scoped.length, up: 0, problem: 0, alarm: 0, unacked: 0, paused: 0 }
    for (const m of scoped) {
      const s = statusKey(m)
      if (s === 'up') c.up++
      else if (s === 'warn' || s === 'down') c.problem++
      if (m.active_alarm) { c.alarm++; if (!m.alarm_acknowledged) c.unacked++ }
      if (m.active === false) c.paused++
    }
    return c
  }, [scoped])
  const displayMonitors = useMemo(() => {
    if (!statFilter || statFilter === 'total') return scoped
    const pred = {
      up:      m => statusKey(m) === 'up',
      problem: m => { const s = statusKey(m); return s === 'warn' || s === 'down' },
      alarm:   m => m.active_alarm,
      unacked: m => m.active_alarm && !m.alarm_acknowledged,
      paused:  m => m.active === false,
    }[statFilter]
    return pred ? scoped.filter(pred) : scoped
  }, [scoped, statFilter])
  const orderedMonitors = useMemo(() => sortMonitorsDefault(displayMonitors, 'heartbeat'), [displayMonitors])
  const pager = usePagination(orderedMonitors, {
    listKey: 'heartbeat-monitors', preset: 'page', resetDeps: [search, teamFilter, groupFilter, tagFilter, stateFilter, statFilter],
    initialPage: readUrlInt('page', 1), initialSize: readUrlInt('ps', null),
  })
  useUrlQuerySync({
    ...monitorUrlState({ teamFilter, groupFilter, tagFilter, search, statFilter, pager }),
    hbs: stateFilter !== 'all' ? stateFilter : null,
    monitor: selected?.id ?? null,
    mtab: selected && detailTab !== 'control' ? detailTab : null,
  })
  const statItems = [
    { key: 'total',   Icon: LayoutDashboard, label: t('hbm.dash.total'),   value: counts.total,   cls: 'total'    },
    { key: 'up',      Icon: CheckCircle2,    label: t('hbm.dash.up'),      value: counts.up,      cls: 'valid', hint: t('hbm.dash.upHint') },
    { key: 'problem', Icon: TriangleAlert,   label: t('hbm.dash.problem'), value: counts.problem, cls: 'critical', hint: t('hbm.dash.problemHint') },
    { key: 'alarm',   Icon: Siren,           label: t('hbm.dash.alarm'),   value: counts.alarm,   cls: 'high'     },
    { key: 'unacked', Icon: BellDot,         label: t('hbm.dash.unacked'), value: counts.unacked, cls: 'warning', hint: t('mondash.unackedHint') },
    { key: 'paused',  Icon: PauseCircle,     label: t('hbm.dash.paused'),  value: counts.paused,  cls: 'paused'   },
  ]
  const onStatClick = (key) => setStatFilter(k => k === key ? null : key)
  const toggleStats = () => { if (statsVisible) setStatFilter(null); setStatsVisible(v => !v) }
  function statusBadge(m) {
    return <MonitorStatusBadge status={statusKey(m)}>{t(stateLabelKey(m))}</MonitorStatusBadge>
  }

  // Kart ızgarası yalnız KENDİ verisi değişince çizilir; işleyiciler olay anında en güncel kopyadan okunur.
  const cardEv = useCardHandlers({ openDetail, toggleBulk, resume, openEdit, openDuplicate, deleteMonitor, openRotate })
  const cardGrid = useMemo(() => (
    <div className="upt-grid" data-density={density}>
      {pager.pageItems.map(m => (
        <HeartbeatMonitorCard key={m.id} monitor={m} status={statusKey(m)} badge={statusBadge(m)} canEdit={canManageRow(m)} density={density}
          onOpen={() => cardEv.current.openDetail(m)}
          onCreateKey={canRotateRow(m) ? (row) => cardEv.current.openRotate(row) : undefined}
          spark={sparks[String(m.id)]} sla={sla.data[String(m.id)]} slaDays={sla.days}
          select={canManageRow(m) && (
            <Checkbox className={CARD_CHECK} checked={bulkSel.has(m.id)} onCheckedChange={() => cardEv.current.toggleBulk(m.id)} aria-label={t('bulk.selectOneFor', m.name)} />
          )}
          actions={(canManageRow(m) || canDeleteRow(m)) && (
            <MonitorCardActions onResume={canManageRow(m) ? () => cardEv.current.resume(m) : undefined} resuming={isResuming(m.id)} rowLabel={m.name}
              onEdit={canManageRow(m) ? () => cardEv.current.openEdit(m) : undefined} onDuplicate={canManageRow(m) ? () => cardEv.current.openDuplicate(m) : undefined}
              editTitle={t('hbm.page.edit')}
              onDelete={canDeleteRow(m) ? () => cardEv.current.deleteMonitor(m) : undefined}
              deleting={deleting === m.id} deleteTitle={t('hbm.page.delete')} />
          )} />
      ))}
    </div>
    // eslint-disable-next-line react-hooks/exhaustive-deps -- çizim girdileri tam; işleyiciler cardEv'den okunur
  ), [pager.pageItems, density, isResuming, deleting, bulkSel, sparks, sla, t, isAdmin, isTeamAdmin, isOwnTeam])

  // Zamanlama önizlemesine tolerans da gider → her beklenen anın "en geç" saati (sunucunun `deadlines[]`)
  const previewExtra = useMemo(() => (graceProblem(form.graceSeconds) ? null : { grace_seconds: Number(form.graceSeconds) }), [form.graceSeconds])

  // ── Ekle / Düzenle formu ── (örtü tıklaması ve Escape KAPATMAZ — veri kaybı önlenir)
  const formModal = modal && (
    <MonitorFormModal onClose={closeEdit} icon={HeartPulse}
      title={modal === 'new' ? t('hbm.page.modalNew') : t('hbm.page.modalEdit')}
      duplicate={!!dupSource} busy={saving}
      busyLabel={saving ? t('mon.saving') : null}
      footer={<>
        <div className="mr-auto flex flex-wrap gap-2">
          {modal !== 'new' && canDeleteRow(modal) && (
            <Button variant="destructive" onClick={() => deleteMonitor(modal)} disabled={deleting === modal.id}><Trash2 size={14} />{t('hbm.page.delete')}</Button>
          )}
        </div>
        <Button variant="secondary" onClick={closeEdit}>{t('hbm.page.cancel')}</Button>
        <Button onClick={save} aria-busy={saving || undefined} disabled={saving || !form.name.trim() || !form.teamId}>{t('hbm.page.save')}</Button>
      </>}>
      {dupSource && <AlertBanner tone="info" icon={Copy}>{t('mon.duplicateHint')}</AlertBanner>}
      {modal === 'new' && teamless && <FormNoTeamAlert />}
      {modal === 'new' && (
        <div data-slot="hbm-form-key-note">
          <AlertBanner tone="info" icon={KeyRound}>
            {t('hbm.form.keyNote')}{' '}
            <HeartbeatGuideButton variant="link" slot="hbm-form-guide" label={t('hbm.guide.openFull')} className="align-baseline" />
          </AlertBanner>
        </div>
      )}
      <FormGrid>
        <FormField full label={t('hbm.form.name')} required {...fe.fieldProps('name')} hint={t('hbm.form.nameHint')}>
          {({ id, describedBy }) => (
            <Input id={id} aria-describedby={describedBy} value={form.name} autoFocus={!!dupSource} placeholder={t('hbm.form.namePlaceholder')}
              onChange={e => { setForm(f => ({ ...f, name: e.target.value })); fe.clear('name') }} />
          )}
        </FormField>
        <PurposeField value={form.purpose} onChange={(v) => setForm(f => ({ ...f, purpose: v }))} fe={fe} />
        <FormField label={t('ping.team')} required {...fe.fieldProps('team_id')}>
          {({ id }) => canPickTeam
            ? <SearchableSelect id={id} value={form.teamId} onChange={v => { setForm(f => ({ ...f, teamId: v })); fe.clear('team_id') }} {...formTeamSelect(modal, teamSelectOptions, pickTeams)} searchThreshold={2} />
            : <Input id={id} value={defaultTeamName || t('ping.noTeam')} disabled />}
        </FormField>
        <FormField label={t('ping.group')} required {...fe.fieldProps('group_name')}>
          {({ id }) => (
            <SearchableSelect id={id} value={form.groupName} onChange={v => { setForm(f => ({ ...f, groupName: v })); fe.clear('group_name') }}
              options={[{ value: '', label: t('ping.noGroup') }, ...groupSelectOptions]}
              creatable onCreate={() => {}} searchThreshold={2} placeholder={t('ping.noGroup')} />
          )}
        </FormField>
        <FormSection title={t('mon.tagsTitle')} required {...fe.fieldProps('tags')} hint={t('mon.tagsHint')}>
          <TagInput value={form.tags} onChange={v => { setForm(f => ({ ...f, tags: v })); fe.clear('tags') }} placeholder={t('mon.tagsPlaceholder')} suggestions={teamTags} />
        </FormSection>
        {/* Zamanlama: aralık ya da cron + izinli / yasak pencereler + tatil + atlanan günler + canlı önizleme (her beklenen
            anın "en geç" saatiyle) — veritabanı sorgusu / sentetik izlemeyle AYNI ortak düzenleyici, nabız sözlüğüyle */}
        <FormSection title={t('hbm.form.scheduleTitle')} hint={t('hbm.form.scheduleHint')}>
          <div data-slot="hbm-schedule-editor" className="min-w-0">
            <ScheduleEditor value={form.schedule} onChange={onScheduleChange}
              fieldErrors={Object.fromEntries(SCHEDULE_ERROR_KEYS.filter((k) => fe.errors?.[k]).map((k) => [k, fe.errors[k]]))}
              minIntervalSeconds={MIN_INTERVAL} canEditHolidays={globalAdmin} wording="heartbeat" previewExtra={previewExtra}
              previewApi={api.monitoring.heartbeatSchedulePreview} />
          </div>
        </FormSection>
        <GraceRuntimeSection form={form} setForm={setForm} fe={fe} />
        <AllowedSourcesSection value={form.allowedSources} onChange={(v) => setForm(f => ({ ...f, allowedSources: v }))} fe={fe} locked={routingLock} />
        <NotifyChannels locked={routingLock}
          notifyEmail={form.notifyEmail} notifyWebhook={form.notifyWebhook}
          alertLevel={form.alertLevel} onAlertLevelChange={v => setForm(f => ({ ...f, alertLevel: v }))}
          onChange={patch => setForm(f => ({ ...f, ...patch }))}
          teamLabel={selectedTeamLabel} teamId={form.teamId}
          groupId={form.notificationGroupId}
          onGroupChange={v => setForm(f => ({ ...f, notificationGroupId: v }))} />
        <NocNotifyField disabled={routingLock} type="HEARTBEAT" checked={form.nocNotify} groupIds={form.nocGroupIds} canOpenSettings={globalAdmin}
          onChange={patch => setForm(f => ({ ...f, ...patch }))} />
        <CheckField checked={form.active} onCheckedChange={v => setForm(f => ({ ...f, active: v }))} label={t('hbm.form.active')} />
      </FormGrid>
      {modal !== 'new' && (
        <ChangeNoteField t={t} id="heartbeat-change-note" value={changeNote} onChange={setChangeNote} />
      )}
      {nocConfirm.dialog}
    </MonitorFormModal>
  )

  // Anahtar pencereleri (oluştur / yenile onayı + bir kez gösterim) — detay açıkken ONUN İÇİNDE (iç içe kabuk)
  const keyDialogs = (
    <>
      {rotateFor && (
        <HeartbeatRotateKeyDialog monitor={rotateFor} onClose={() => setRotateFor(null)} onDone={onRotated}
          onConflict={() => { load() }} />
      )}
      <HeartbeatKeyRevealDialog open={!!reveal} keyRef={keyRef} name={reveal?.name} pingUrl={reveal?.pingUrl}
        kind={reveal?.kind} prevExpiresAt={reveal?.prevExpiresAt} onClose={closeReveal} />
    </>
  )

  const onTimePct = summary.total > 0 ? Math.round((summary.total - summary.fail) * 1000 / summary.total) / 10 : null

  return (
    <div className="upt-page">
      <MonitorPageHeader showActions={!alarmsView.active} type="heartbeat" title={t('hbm.page.title')} subtitle={t('hbm.page.subtitle')}
        count={loading ? null : monitors.length} down={counts.problem}
        refreshEvery={REFRESH_INTERVAL} refreshResetKey={loadNonce} onRefresh={loadAndSync} refreshing={loading} csv
        canWrite={canWrite} onNew={openNew} newLabel={t('hbm.page.add')} csvExtraItems={csvExtraItems}
        extraActions={canWrite ? (
          <Button type="button" variant="outline" className="h-10 sm:h-9 sm:pointer-coarse:h-10" data-slot="hbm-quick-open"
            onClick={() => setQuickOpen(true)}>
            <Zap aria-hidden="true" />{t('hbm.qs.open')}
          </Button>
        ) : null}>
        <div className="flex min-w-0 max-w-full flex-wrap items-center gap-2">
          <MonitorViewSwitch view={alarmsView} />
          <HeartbeatGuideButton slot="hbm-guide-open" />
        </div>
      </MonitorPageHeader>
      <MonitorPageBody view={alarmsView}>
      <MonitorHowBox bullets={[t('hbm.page.how1'), t('hbm.page.how2'), t('hbm.page.how3')]} />
      {ingestSilent && (
        <div data-slot="hbm-ingest-silent">
          <AlertBanner tone="warning" icon={Info} title={t('hbm.page.silentTitle')}>
            {ingestSilent.since ? t('hbm.page.silentBodySince', formatDateSec(ingestSilent.since)) : t('hbm.page.silentBody')}
          </AlertBanner>
        </div>
      )}
      <MonitorStatsSection
        loading={loading} total={monitors.length}
        statsVisible={statsVisible} onToggle={toggleStats}
        items={statItems} activeFilter={statFilter}
        onStatClick={onStatClick} onClearFilter={() => setStatFilter(null)}
        shownCount={displayMonitors.length} />
      {!loading && monitors.length > 0 && (
        <div className="upt-toolbar" style={{ justifyContent: 'flex-end', gap: 8 }}>
          <CardDensityToggle value={density} onChange={setDensity} className="mr-auto" />
          <SearchableSelect value={stateFilter} onChange={setStateFilter} options={stateFilterOptions} searchThreshold={20} ariaLabel={t('hbm.page.stateFilter')} />
          {hasGroupOptions && <SearchableSelect value={groupFilter} onChange={setGroupFilter} options={groupFilterOptions} searchThreshold={2} ariaLabel={t('flt.group')} />}
          {hasTagOptions && <SearchableSelect value={tagFilter} onChange={setTagFilter} options={tagFilterOptions} searchThreshold={2} ariaLabel={t('flt.tag')} />}
          {hasTeamOptions && <SearchableSelect value={teamFilter} onChange={setTeamFilter} options={teamOptions} ariaLabel={t('flt.team')} />}
          <Input type="text" className="w-full sm:w-auto sm:max-w-xs sm:min-w-[200px]" placeholder={t('hbm.page.searchPlaceholder')} aria-label={t('hbm.page.searchPlaceholder')}
            value={search} onChange={e => setSearch(e.target.value)} data-page-search="" />
        </div>
      )}
      {loading ? <LoadingBlock label={t('tbl.loading')} fullWidth /> : loadError && monitors.length === 0 ? (
        <AlertBanner tone="danger" title={t('mon.loadError')} role="alert"
          actions={<Button variant="secondary" size="sm" className="pointer-coarse:h-10" onClick={load}>{t('hist.retry')}</Button>}>
          {String(loadError)}
        </AlertBanner>
      ) : monitors.length === 0 ? (
        <MonitorEmptyState type="heartbeat" canWrite={canWrite} onNew={openNew} onImported={loadAndSync} title={canWrite ? t('hbm.page.emptyAdmin') : t('hbm.page.empty')}
          description={canWrite ? t('hbm.page.emptyHintAdmin') : t('hbm.page.emptyHint')}
          extraActions={<>
            {canWrite && (
              <Button type="button" className="pointer-coarse:h-10" data-slot="hbm-empty-quick" onClick={() => setQuickOpen(true)}>
                <Zap aria-hidden="true" />{t('hbm.qs.open')}
              </Button>
            )}
            <HeartbeatGuideButton slot="hbm-empty-guide" className="pointer-coarse:h-10" />
          </>} />
      ) : (
        <>
        <BulkActionBar selected={bulkSel} items={pager.pageItems.filter(canManageRow)} teams={teams} canDelete={canDeleteRow} nocType="HEARTBEAT"
          api={{ update: api.monitoring.updateHeartbeatMonitor, remove: api.monitoring.deleteHeartbeatMonitor }}
          onClear={() => setBulkSel(new Set())} onPrune={setBulkSel} onDone={load}
          onToggleAll={() => setBulkSel((s) => { const vis = pager.pageItems.filter(canManageRow); const all = vis.every((m) => s.has(m.id)); return all ? new Set() : new Set(vis.map((m) => m.id)) })} />
        {cardGrid}
        <PaginationBar {...pager} />
        </>
      )}
      {/* ── Detay penceresi ── */}
      {selected && (
        <MonitorDetailModal onClose={closeDetail} status={statusKey(selected)} badge={statusBadge(selected)}
          title={selected.name}
          noc={{ type: 'HEARTBEAT', monitor: selected, rowLabel: selected.name, canEdit: canManageRow(selected) }}
          subtitle={<ScheduleLine monitor={selected} />}
          actions={
            <MonitorModalActions
              onResume={canManageRow(selected) && !selected.active ? () => resume(selected) : undefined}
              resuming={isResuming(selected.id)}
              onEdit={canManageRow(selected) ? () => openEdit(selected) : undefined}
              editTitle={t('hbm.page.edit')}
              onDuplicate={canManageRow(selected) ? () => openDuplicate(selected) : undefined}
              onDelete={canDeleteRow(selected) ? () => deleteMonitor(selected) : undefined}
              deleting={deleting === selected.id}
              deleteTitle={t('hbm.page.delete')}
              onClose={closeDetail}>
              {canRotateRow(selected) && (
                <Button type="button" variant="outline" size="icon-sm" data-slot="hbm-rotate-open"
                  className={cn(MON_ACT, 'pointer-coarse:size-10', MON_ACT_TONE.edit)}
                  onClick={() => openRotate(selected)}
                  title={selected.has_key ? t('hbm.conn.rotate') : t('hbm.card.createKey')}
                  aria-label={selected.has_key ? t('hbm.conn.rotate') : t('hbm.card.createKey')}>
                  <KeyRound size={13} aria-hidden="true" />
                </Button>
              )}
              <CopyLinkButton iconOnly variant="outline" />
            </MonitorModalActions>
          }>
          <ProblemNote monitor={selected} canCreateKey={canRotateRow(selected)} onCreateKey={openRotate} />
          <RejectedNote monitor={selected} onOpen={() => setDetailTab('connection')} />
          <DetailDivider className="mt-3" />
          <DetailSummary items={[
            { key: 'state', value: t(stateLabelKey(selected)), label: t('hbm.detail.state') },
            { key: 'ontime', value: onTimePct != null ? formatPercent(onTimePct) : '—',
              label: `${t('hbm.detail.onTime')}${summary.total > 0 ? ` · ${summary.total - summary.fail}/${summary.total}` : ''}`, hint: t('hbm.detail.onTimeHint') },
            { key: 'last', value: selected.last_ping_at ? (relativeTime(selected.last_ping_at, t) || formatDateSec(selected.last_ping_at)) : '—',
              label: selected.last_signal ? `${t('hbm.card.lastSignal')} · ${t(signalLabelKey(selected.last_signal))}` : t('hbm.card.lastSignal') },
            selected.active !== false && selected.next_expected_at && { key: 'next', value: formatDateSec(selected.next_expected_at), label: t('hbm.card.nextExpected'), time: true },
            hasDuration(selected.last_run_ms) && { key: 'run', value: durationText(selected.last_run_ms, t), label: t('hbm.card.lastRun') },
          ]} />
          <DetailDivider />
          <DetailTabs value={detailTab} onValueChange={setDetailTab}
            countsFor={{ kind: 'heartbeat', monitorId: selected.id, notesType: 'HEARTBEAT', notesTarget: selected.name, openAlerts: selected.active_alarm ? 1 : 0 }}
            tabs={[['control', t('hbm.detail.tabSignals')], ['timeline', t('hbm.detail.tabTimeline'), { icon: HeartPulse }],
              ['connection', t('hbm.detail.tabConnection'), { icon: KeyRound }],
              ['alerts', t('ping.tabAlerts')], ['chart', t('hbm.detail.tabChart')], ['notes', t('ping.tabGuide')],
              ['changes', t('chg.tab')]]}>
            <TabsContent value="control">
              <CheckHistoryTab kind="heartbeat" monitorId={selected.id} listKey="heartbeat-history" reloadSignal={histReload}
                columns={[t('hbm.detail.colTime'), t('hbm.detail.colSignal'), t('hbm.detail.colDuration'), t('hbm.detail.colDetail')]}
                onCounts={(c) => setSummary({ total: c.total, fail: c.fail })}
                renderRow={(c) => {
                  const code = c.exit_code != null && c.exit_code !== '' ? t('hbm.exitCode', c.exit_code) : null
                  // Sistemce yeniden yorumlanan sinyal (örn. "çok kısa bitti" → başarısız): gerekçe dilde, ham kod asla
                  const reasonKey = signalReasonKey(c.reason)
                  const detail = [code, c.message, c.run_id ? `#${c.run_id}` : null].filter(Boolean).join(' · ')
                  return (<>
                    <span className="upt-rt-time">{formatDateSec(c.received_at)}</span>
                    <span className={signalTone(c)}>
                      {t(signalLabelKey(c.signal))}{c.late === true && c.signal === 'SUCCESS' ? ` · ${t('hbm.signalLate')}` : ''}
                    </span>
                    <span className="upt-rt-ms">{hasDuration(c.duration_ms) ? durationText(c.duration_ms, t) : '—'}</span>
                    <span data-slot="hbm-history-detail" className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {reasonKey && <span data-slot="hbm-history-reason" data-reason={c.reason} className="font-medium text-destructive">{t(reasonKey)}{detail ? ' · ' : ''}</span>}
                      {detail || (reasonKey ? '' : '—')}
                    </span>
                  </>)
                }} />
            </TabsContent>
            <TabsContent value="timeline"><HeartbeatTimeline monitorId={selected.id} reloadSignal={histReload} /></TabsContent>
            <TabsContent value="connection">
              <HeartbeatConnectionTab monitor={selected} onRotate={() => openRotate(selected)} onChanged={onConnChanged} />
            </TabsContent>
            <TabsContent value="alerts"><AlertHistory domain={selected.name} types={alertTypesFor('heartbeat')} /></TabsContent>
            <TabsContent value="chart">
              <Suspense fallback={<LoadingBlock label={t('modal.loading')} className="upt-modal-loading" />}>
                <ResponseTimeChart monitorId={selected.id} kind="heartbeat" />
              </Suspense>
            </TabsContent>
            <TabsContent value="notes">
              <Suspense fallback={<LoadingBlock label={t('modal.loading')} className="upt-modal-loading" />}>
                <MonitorNotes type="HEARTBEAT" target={selected.name} teamId={selected.team_id} canManage={canManageRow(selected)} />
              </Suspense>
            </TabsContent>
            <TabsContent value="changes">
              <Suspense fallback={<LoadingBlock label={t('modal.loading')} className="upt-modal-loading" />}>
                <ChangeHistoryTab t={t} kind="heartbeat" monitorId={selected.id} teamNames={teamNameById}
                  canManage={canDeleteRow(selected)}
                  onRestored={() => { reloadAndSyncDetail(load, selected.id, setSelected); setHistReload((k) => k + 1) }} />
              </Suspense>
            </TabsContent>
          </DetailTabs>
          {formModal}
          {keyDialogs}
        </MonitorDetailModal>
      )}
      {!selected && formModal}
      {!selected && keyDialogs}
      </MonitorPageBody>
      {quickOpen && (
        <Suspense fallback={null}>
          <HeartbeatQuickSetup open onClose={() => setQuickOpen(false)} initialForm={newForm()} toPayload={payloadFromForm}
            teamOptions={quickTeamOptions} canPickTeam={canPickTeam} fixedTeamName={defaultTeamName} existingNames={existingNames}
            onCreated={() => { loadAndSync() }} onAdvanced={openNewWith}
            onOpenMonitor={(row) => { setQuickOpen(false); openDetail(freshestRow(row, monitors)) }} />
        </Suspense>
      )}
      {crontabOpen && (
        <Suspense fallback={null}>
          <CrontabImportDialog open onClose={() => setCrontabOpen(false)} initialForm={newForm()} toPayload={payloadFromForm}
            teamOptions={quickTeamOptions} canPickTeam={canPickTeam} fixedTeamName={defaultTeamName} existingNames={existingNames}
            onCreated={() => { loadAndSync() }} />
        </Suspense>
      )}
    </div>
  )
}
