import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import {
  ArrowLeft, ArrowRight, Building2, Check, ChevronDown, Copy, CopyPlus, Download, Eye, FileDown, Filter, FolderPlus, ImageDown, LayoutGrid, Link2,
  Palette, Pencil, Plus, RadioTower, Redo2, RefreshCw, RotateCcw, Send, Smartphone, Trash2, Tv, Undo2, Upload, Users,
} from 'lucide-react'
import { api, formatDate } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useUserPrefs } from '../../hooks/useUserPrefs.js'
import { useUrlQuerySync, readUrlParam } from '../../hooks/useUrlQuerySync.js'
import { useCoarsePointer } from '../../hooks/useCoarsePointer.js'
import { useIsMobile } from '../../hooks/use-mobile.js'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
import { downloadBlob } from '../../utils/csvExport.js'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { clientFailure } from '../../utils/errorMessages.js'
import { setSubPageMeta, tabMetaKey } from '../../utils/pageMeta.js'
import { hasOpenDialog, hasOpenPopup } from '../techerror/capture/panelWindow.js'
import PageHeader from '../ui/PageHeader.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import { LoadingBlock } from '../ui/Progress.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { Button } from '@/components/shadcn/button'
import { Item, ItemActions, ItemContent, ItemDescription, ItemGroup, ItemMedia, ItemTitle } from '@/components/shadcn/item'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/shadcn/tabs'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import {
  CHANNEL_REPORTS, MAX_WIDGETS, NOC_CONSOLE, NOC_PRESET, ONCALL_ROUTINES, STAT_PRESET, addWidget, addableTypes, catalogEntry, defaultLayout,
  effectiveLayout, moveWidget, moveWidgetTo, normalizeLayout, presetLayout, removeWidget, resizeWidget, scopeCaps, scopeLost, setWidgetScope,
  setWidgetSettings, setWidgetStyle, toDoc, typeVisible, visibleWidgets, widgetScope,
} from './myDashModel.js'
import {
  DASH_RANGES, PHONE_IDS_MAX, RANGE_TYPES, REFRESH_SECS, dashSettings, docPersonalized, phoneHidden, phoneOrder, pollMsOf, settingsLost, widgetLabel,
} from './dashSettingsModel.js'
import {
  DOC_MAX_BYTES, EMPTY_UNDO, MAIN_ID, MAX_DASHBOARDS, PREFERENCES_TOO_LARGE, TEAM_PREFIX, boardsLost, composeDoc, copyName, docBytes, exportBoard, exportFileName,
  knownIdsOf, lastRedo, lastUndo, moveBoard, newBoardId, parseShareValue, readStoredActive, redoPop, resolveActive, sameBoardsDoc,
  splitDoc, undoPop, undoPush, writeStoredActive,
} from './dashboardsModel.js'
import { useTeamDashboards } from './useTeamDashboards.js'
import { BoardNameDialog, ImportDialog, PublishDialog, ShareDialog } from './BoardDialogs.jsx'
import { DashPollContext, DashRangeContext } from './dashContext.js'
import WidgetSettingsDialog from './WidgetSettingsDialog.jsx'
import { scopeChipsOf, scopeTeamOptions } from './scopeLabels.js'
import ScopeDialog from './ScopeDialog.jsx'
import { WIDGETS } from './widgets.jsx'
import MyDashTv from './MyDashTv.jsx'
import { buildSnapshot } from './mydashSnapshotModel.js'

/** Pano dönemi seçeneklerinin etiketleri (`auto` = her kutu kendi dönemi). */
const RANGE_LABEL = Object.freeze({ auto: 'mydash.dash.rangeAuto', '24h': 'mydash.dash.range24h', '7d': 'mydash.dash.range7d' })
/** Yenileme sıklığı seçeneklerinin etiketleri. */
const REFRESH_LABEL = Object.freeze({ 30: 'mydash.dash.refresh30', 60: 'mydash.dash.refresh60', 120: 'mydash.dash.refresh120', 300: 'mydash.dash.refresh300' })
/** Sunucunun düşürdüğü kişiselleştirme alanlarının adları (eski sürüm sunucu). */
const LOST_LABEL = Object.freeze({ title: 'mydash.lost.title', thresholds: 'mydash.lost.thresholds', range: 'mydash.lost.range',
  refresh: 'mydash.lost.refresh', phone: 'mydash.lost.phone', note: 'mydash.lost.note', links: 'mydash.lost.links' })

/** Metin girilen bir öğe mi (geri al kısayolu orada tarayıcının kendi geri almasına bırakılır)? */
function isEditableTarget(el) {
  if (!el || typeof el !== 'object') return false
  const tag = String(el.tagName || '').toUpperCase()
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable === true
}

/** Klavye olayı Ctrl/⌘ + harf mi? Latin olmayan düzende fiziksel tuş (`KeyZ`) okunur. */
function letterKey(e, letter) {
  const k = String(e.key || '')
  if (/^[a-zA-Z]$/.test(k)) return k.toLowerCase() === letter
  return e.code === 'Key' + letter.toUpperCase()
}

/**
 * Izgara YOĞUN yerleşimli (`grid-flow-row-dense`): orta kutunun sığmadığı satır sonundaki boşluğu sonraki küçük kutu
 * doldurur — karışık boyutlarda delik kalmaz. Klavye/ekran okuyucu sırası liste sırasıdır (taşı düğmeleri onu değiştirir).
 *
 * "Panom" — kişisel pano (2026-10-11, kullanıcı kararı "Yeni 'Panom' sekmesi"; mevcut Pano değişmedi). Kullanıcı
 * katalogdan kutu ekler, kaldırır, boyutlandırır (küçük / orta / geniş) ve sıralar (masaüstünde sürükle-bırak, her
 * yerde ← → düğmeleri). Yerleşim kullanıcı tercihi `dashboard` anahtarında, sunucuda (her cihazda aynı pano).
 * Kutular mevcut uçları kullanır ve kendi kapsam/izin kurallarını taşır; yetkisi olmayan kutu ne katalogda ne panoda
 * görünür. "TV modu" (URL `md_tv=1`) duvar ekranı katmanını açar.
 *
 * Birden çok pano (P-A, 2026-12-25): kişi en çok 8 adlı pano tutar (ilki belgenin kendisi, ek panolar `dashboard.dashboards`
 * içinde); sekme şeridi (telefonda seçici), etkin sekme URL'de (`md_d`) ve tarayıcıda hatırlanır. Takım yöneticisinin
 * yayımladığı takım panosu salt okunur ek sekmedir ("Takım: <takım>"). Dışa / içe aktarma, bağlantıyla paylaşma (eklemeden
 * önce sorulur) ve pano başına geri al / yinele (yalnız bellekte, ≤ 20 adım).
 */
export default function MyDashPage({ nocConsole = false }) {
  const t = useT()
  const prefs = useUserPrefs()
  const { perms, scope, canView: canViewPerm, loaded: permsLoaded = true, failed: permsFailed = false, refresh: refreshPerms } = usePermissions()
  // 7/24 konsolu kapısı: sunucunun CANLI kapsamı (60 sn'de bir tazelenir — takıma eklenen / çıkarılan yeniden girmeden
  // görür); eski sunucu `scope` göndermezse App'in giriş anındaki bilgisi (`nocConsole`). İzin matrisinde anahtarı yok —
  // katalog bunu sahte izinle sorar (2026-10-13).
  const consoleOk = typeof scope?.noc_console === 'boolean' ? scope.noc_console : !!nocConsole
  // Kanal teknik hata raporu modülü (R14 inceleme): menü girişiyle aynı kural — yalnız açık `false` kapalı; scope yok (eski
  // sunucu) = sunulur
  const channelReportsOk = scope?.channel_reports !== false
  // Nöbet Rutinleri modülü (2026-11-26): yalnız açık `true` açıktır — eski sunucu alanı göndermez → kutu sunulmaz
  const oncallRoutinesOk = scope?.oncall_routines === true
  const canView = useCallback((p) => (p === NOC_CONSOLE ? consoleOk
    : p === CHANNEL_REPORTS ? channelReportsOk
    : p === ONCALL_ROUTINES ? oncallRoutinesOk
    : canViewPerm(p)),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [perms, consoleOk, channelReportsOk, oncallRoutinesOk])
  const { showConfirm } = useDialog()
  const coarse = useCoarsePointer()
  const [refreshKey, setRefreshKey] = useState(0)
  const [edit, setEdit] = useState(false)
  const [catalogOpen, setCatalogOpen] = useState(false)
  const [tv, setTv] = useState(() => readUrlParam('md_tv') === '1')
  const [dragId, setDragId] = useState(null)
  const [overId, setOverId] = useState(null)
  const [announce, setAnnounce] = useState('')
  const [retryingPerms, setRetryingPerms] = useState(false)
  // Kutu kapsamı (R3, 2026-12-10): düzenlenen / kapsamla eklenecek kutu
  const [scopeEdit, setScopeEdit] = useState(null)
  const [scopeLostShown, setScopeLostShown] = useState(false)
  // Kişiselleştirme (P-C, 2026-12-24): ayarları düzenlenen kutu; sunucunun düşürdüğü alanlar (eski sürüm)
  const [settingsEditId, setSettingsEditId] = useState(null)
  const [lostKinds, setLostKinds] = useState([])
  // Birden çok pano (P-A): istenen sekme (URL → tarayıcıda hatırlanan), paylaşım bağlantısı, açık pencere, bildirimler
  const [requested, setRequested] = useState(() => readUrlParam('md_d', null) || readStoredActive())
  const [importLink, setImportLink] = useState(() => readUrlParam('md_import', null))
  const [dialog, setDialog] = useState(null)
  const [notice, setNotice] = useState(null)
  const [sizeRefused, setSizeRefused] = useState(false)
  // Kayıt sunucuda kalıcı retle düştü (4xx, boyut dışı): ör. önceki sürüm podu yeni belge biçimini kabul etmedi
  const [saveRejected, setSaveRejected] = useState(false)
  const [boardsLostShown, setBoardsLostShown] = useState(false)
  const [undo, setUndo] = useState(EMPTY_UNDO)
  const sentRef = useRef(null)
  const isPhone = useIsMobile()
  const rangeLabelId = useId()
  const refreshId = useId()
  const boardSelectId = useId()

  // ── Panolar (P-A) ─────────────────────────────────────────────────────────────────────────────────────────────────
  const parts = useMemo(() => splitDoc(prefs.dashboard), [prefs.dashboard])
  // Yetkiler gelmeden düzenleme / kayıt yok (2026-10-12): varsayılan düzen yetkiye göre süzülür; boş snapshot'la
  // kaydedilirse yetkili kutular belgeden düşerdi.
  const canEdit = !!prefs.ready && permsLoaded
  const teamEnabled = canEdit && canViewPerm('mydash.team_publish')
  const team = useTeamDashboards(teamEnabled)
  const ownBoards = useMemo(() => [
    { id: MAIN_ID, kind: 'own', name: parts.mainName, body: parts.main },
    ...parts.extras.map((e) => ({ ...e, kind: 'own' })),
  ], [parts])
  const teamBoards = team.boards
  const allBoards = useMemo(() => [...ownBoards, ...teamBoards], [ownBoards, teamBoards])
  const allIds = useMemo(() => allBoards.map((b) => b.id), [allBoards])
  const activeId = resolveActive([requested, parts.active], allIds)
  const board = allBoards.find((b) => b.id === activeId) || allBoards[0]
  const isTeam = board.kind === 'team'
  const editOn = edit && !isTeam
  const canEditBoard = canEdit && !isTeam
  const boardsFull = ownBoards.length >= MAX_DASHBOARDS
  const tabLabel = useCallback((b) => (b.kind === 'team'
    ? t('mydash.team.tab', b.teamName || t('mydash.wscope.teamUnnamed'))
    : (b.name || t('mydash.title'))), [t])
  const boardTitle = useCallback((b) => (b.kind === 'team' ? (b.name || tabLabel(b)) : tabLabel(b)), [tabLabel])

  // Etkin sekme ancak panolar okunduktan sonra kesinleşir: takım panoları (ya da tercihler) gelmeden istenen sekme düşürülmez
  const teamSettled = !teamEnabled || (team.state !== 'idle' && team.state !== 'loading')
  const settled = prefs.status !== 'loading' && (permsLoaded || permsFailed) && teamSettled
  const teamPending = !settled && !!requested && requested.startsWith(TEAM_PREFIX) && !allIds.includes(requested)

  useUrlQuerySync({
    md_tv: tv ? '1' : null,
    md_d: settled ? (activeId === MAIN_ID ? null : activeId) : (requested && requested !== MAIN_ID ? requested : null),
    md_import: importLink || null,
  }, { debounceMs: 0 })
  useEffect(() => { if (settled) writeStoredActive(activeId) }, [settled, activeId])

  // Sayfa başlığı: adlı pano ya da takım panosu sekmenin başlığına yazılır; sayfa sökülünce istek kalkar
  const metaName = board.kind === 'team' || board.name ? boardTitle(board) : null
  useEffect(() => {
    setSubPageMeta(metaName ? { tab: 'mydash', key: tabMetaKey('mydash'), name: metaName } : null)
  }, [metaName])
  useEffect(() => () => setSubPageMeta(null), [])

  const body = board.body
  const list = useMemo(() => effectiveLayout(body, canView), [body, canView])
  // Pano ayarları (P-C): dönem (null = her kutu kendi dönemi), yenileme sıklığı, ayrı telefon düzeni (null = masaüstüyle aynı)
  const settings = useMemo(() => dashSettings(body), [body])
  const phoneIds = settings.phoneWidgets
  const phoneSeparate = Array.isArray(phoneIds)
  const pollMs = pollMsOf(settings.refreshSec)
  const shown = useMemo(() => visibleWidgets(list, canView), [list, canView])
  // TV'de panolar arası dönüş: her panonun çizilebilir kutuları ve kendi dönemi / yenileme sıklığı (boş pano dönüşe girmez)
  const tvBoards = useMemo(() => allBoards.map((b) => {
    const s = dashSettings(b.body)
    return { id: b.id, name: boardTitle(b), widgets: visibleWidgets(effectiveLayout(b.body, canView), canView), range: s.range, pollMs: pollMsOf(s.refreshSec) }
  }).filter((x) => x.widgets.length > 0), [allBoards, canView, boardTitle])
  const anyScoped = useMemo(() => list.some((w) => widgetScope(w)) || (tv && tvBoards.some((b) => b.widgets.some((w) => widgetScope(w)))),
    [list, tv, tvBoards])
  const importOpen = dialog?.kind === 'import' || (!!importLink && canEdit && !tv)
  const scopeTeams = useScopeTeams(anyScoped || !!scopeEdit || importOpen, scope?.monitoring_all)
  const visibleTeamIds = useMemo(() => (scopeTeams.state === 'ok' ? new Set(scopeTeams.options.map((o) => Number(o.value))) : null),
    [scopeTeams])

  // Eski sürüm sunucu kapsam alanını, kişiselleştirme alanlarını ya da ek panoları düşürdüyse (kayıttan dönen belgede yok)
  // kullanıcıya BİR kez söylenir; yeniden gönderilmez (döngü yok)
  useEffect(() => {
    const sent = sentRef.current
    // Kendi iyimser güncellememiz (aynı nesne) henüz sunucu yanıtı değil — bekle
    if (!sent || prefs.dashboard === sent.raw) return
    // İlk FARKLI belge sunucunun yanıtıdır: bir kez değerlendirilir, sonra bırakılır (sonraki sekmeler arası okumalar
    // kullanıcının başka sekmedeki bilinçli değişikliğini "sunucu düşürdü" diye bildirmesin)
    sentRef.current = null
    const saved = prefs.dashboard
    if (sent.boards && boardsLost(sent.raw, saved)) setBoardsLostShown(true)
    const savedBody = sent.boardId === MAIN_ID ? saved : (splitDoc(saved).extras.find((e) => e.id === sent.boardId)?.body ?? null)
    if (!savedBody) return
    const scopeGone = !!sent.list && scopeLost(sent.list, savedBody)
    const lost = sent.doc ? settingsLost(sent.doc, savedBody) : []
    if (scopeGone) setScopeLostShown(true)
    if (lost.length) setLostKinds(lost)
  }, [prefs.dashboard])
  // Kayıt kalıcı retle düştü (4xx): gönderdiğimiz belge sunucuya hiç yazılmadı — sonraki okuma sunucunun eski belgesini
  // getirir; bu "eski sürüm alanları düşürdü" DEĞİLDİR, denetim bırakılır (yanlış bant çıkmasın)
  // Ret görünür bir bantla söylenir (inceleme 2026-12-25): değişiklik bu sekmede görünür ama saklanmadı, yenilenince kaybolur.
  // 64 KB sınırı (PREFERENCES_TOO_LARGE, sunucu yeniden eklenen ek panolarla aştı) boyut bandını, oturumun bitmesi (401)
  // hiçbir bandı açmaz (oturum yolu yönlendirir). Sayaç ilk çizimde okunur — yeniden takılan sayfa eski reddi söylemez.
  const rejectSeenRef = useRef(prefs.dashboardRejected || 0)
  useEffect(() => {
    const n = prefs.dashboardRejected || 0
    if (n === rejectSeenRef.current) return
    rejectSeenRef.current = n
    if (!n) return
    sentRef.current = null
    if (prefs.dashboardRejectStatus === 401) return
    if (prefs.dashboardRejectCode === PREFERENCES_TOO_LARGE) setSizeRefused(true)
    else setSaveRejected(true)
  }, [prefs.dashboardRejected, prefs.dashboardRejectCode, prefs.dashboardRejectStatus])
  // Geri al yığını yalnız bu sekmenin değişikliklerini tutar: tercihler sunucudan FARKLI bir belgeyle yeniden okunursa
  // (başka sekme / cihaz) yığın bırakılır — eski bir gövdeyi geri getirmek oradaki değişikliği ezerdi
  const hydratedRef = useRef(prefs.hydratedKeys)
  const lastDashRef = useRef(prefs.dashboard)
  useEffect(() => {
    if (prefs.hydratedKeys !== hydratedRef.current) {
      hydratedRef.current = prefs.hydratedKeys
      if (!sameBoardsDoc(lastDashRef.current, prefs.dashboard)) setUndo(EMPTY_UNDO)
    }
    lastDashRef.current = prefs.dashboard
  }, [prefs.hydratedKeys, prefs.dashboard])

  // Telefon düzeni (P-C): 768 px altında ızgara telefon sırasıyla ve yalnız telefonda gösterilen kutularla çizilir (alan yoksa
  // masaüstü düzeni). TV her zaman masaüstü düzenini kullanır.
  const gridShown = useMemo(() => (isPhone ? visibleWidgets(phoneOrder(list, phoneIds), canView) : shown),
    [isPhone, list, phoneIds, canView, shown])
  const hiddenOnPhone = useMemo(() => (isPhone ? visibleWidgets(phoneHidden(list, phoneIds), canView) : []), [isPhone, list, phoneIds, canView])
  // Pano dönemini İZLEYEN kutular (yalnız ucu aralık alanlar) — sayfa hangilerinin izlediğini söyler
  const rangeFollowerNames = useMemo(() => shown.filter((w) => RANGE_TYPES.includes(w.type)).map((w) => widgetLabel(w, t)), [shown, t])
  const addable = useMemo(() => addableTypes(list, canView), [list, canView])
  const isVisible = useCallback((w) => typeVisible(w.type, canView), [canView])
  const presetAvailable = typeVisible('noc_light', canView)
  const statWallAvailable = STAT_PRESET.some((p) => typeVisible(p.type, canView))
  // Katalog iki grupta: kutular ve renkli paneller (tek gösterge)
  const addableWidgets = addable.filter((type) => catalogEntry(type)?.group !== 'stat')
  const addableStats = addable.filter((type) => catalogEntry(type)?.group === 'stat')

  const titleOf = (type) => t('mydash.w.' + type)
  // Kutunun gösterilen adı: özel ad (P-C) ya da varsayılan çevrilmiş ad
  const labelOf = (w) => widgetLabel(w, t)

  // ── Kayıt ─────────────────────────────────────────────────────────────────────────────────────────────────────────

  // Değişen parçalarla bütün belge: ilk pano varsayılan düzendeyken liste (ek pano / ad / known) gönderiliyorsa ilk panonun
  // gövdesi izleyicinin varsayılan düzeniyle somutlaştırılır — `widgets` her zaman dizi (önceki sürümün podu widgets'sız
  // belgeyi kalıcı 400 ile reddeder; sunucu da varsayılan düzende ek panosuz belgeyi null'a indirip adı atardı)
  const buildDoc = (over) => composeDoc({
    main: parts.main, mainName: parts.mainName, extras: parts.extras, active: activeId, known: knownIdsOf(prefs.dashboard),
    defaultMain: toDoc(defaultLayout(canView), null), ...over,
  })

  // Belgeyi kaydeder (iyimser + gecikmeli PUT). 64 KB'ı aşacaksa reddeder ve söyler (sunucu da 400 verirdi; yerel değişiklik
  // sessizce kaybolmasın). `boardId` + gönderilen gövde "eski sunucu düşürdü mü" denetimi için saklanır.
  const saveDoc = (doc, { boardId, body: sentBody = null } = {}) => {
    if (docBytes(prefs.prefs, doc) > DOC_MAX_BYTES) { setSizeRefused(true); return false }
    const sentList = sentBody && Array.isArray(sentBody.widgets) && sentBody.widgets.some((w) => w && w.scope) ? normalizeLayout(sentBody) : null
    const sentDoc = sentBody && docPersonalized(sentBody) ? sentBody : null
    const withBoards = !!doc && (Array.isArray(doc.dashboards) && doc.dashboards.length > 0 || !!doc.name)
    sentRef.current = sentList || sentDoc || withBoards ? { boardId, list: sentList, doc: sentDoc, raw: doc, boards: withBoards } : null
    setScopeLostShown(false)
    setLostKinds([])
    setSizeRefused(false)
    setSaveRejected(false)
    setBoardsLostShown(false)
    prefs.setDashboard(doc)
    return true
  }

  const bodyOfBoard = (id) => (id === MAIN_ID ? parts.main : (parts.extras.find((e) => e.id === id)?.body ?? null))

  // Bir panonun gövdesini değiştirir; geri al yığınına önceki gövde itilir (`record` false: geri al / yinele kendisi)
  const commitBody = (boardId, nextBody, { message, label, record = true } = {}) => {
    if (!canEdit || boardId.startsWith(TEAM_PREFIX)) return false
    const prev = bodyOfBoard(boardId)
    const doc = boardId === MAIN_ID
      ? buildDoc({ main: nextBody })
      : buildDoc({ extras: parts.extras.map((e) => (e.id === boardId ? { ...e, body: nextBody } : e)) })
    if (!saveDoc(doc, { boardId, body: nextBody })) return false
    if (record) setUndo((u) => undoPush(u, boardId, { body: prev, label: label || message || t('mydash.undo.change') }))
    if (message) setAnnounce(message)
    return true
  }

  const apply = (next, message, nextSettings = settings) => {
    if (!canEditBoard) return
    const doc = toDoc(next, nextSettings)
    commitBody(activeId, doc, { message })
  }

  // ── Geri al / yinele ──────────────────────────────────────────────────────────────────────────────────────────────
  const undoEntry = canEditBoard ? lastUndo(undo, activeId) : null
  const redoEntry = canEditBoard ? lastRedo(undo, activeId) : null
  const doUndo = () => {
    if (!canEditBoard) return false
    const res = undoPop(undo, activeId, bodyOfBoard(activeId))
    if (!res) return false
    if (!commitBody(activeId, res.entry.body, { record: false, message: t('mydash.undo.done', res.entry.label) })) return false
    setUndo(res.stacks)
    return true
  }
  const doRedo = () => {
    if (!canEditBoard) return false
    const res = redoPop(undo, activeId, bodyOfBoard(activeId))
    if (!res) return false
    if (!commitBody(activeId, res.entry.body, { record: false, message: t('mydash.undo.redone', res.entry.label) })) return false
    setUndo(res.stacks)
    return true
  }
  const keyRef = useRef(null)
  keyRef.current = { doUndo, doRedo, tv }
  useEffect(() => {
    const onKey = (e) => {
      if (e.defaultPrevented || e.altKey || e.isComposing || !(e.ctrlKey || e.metaKey)) return
      const h = keyRef.current
      if (!h || h.tv) return
      const z = letterKey(e, 'z')
      const y = letterKey(e, 'y')
      if (!z && !y) return
      if (isEditableTarget(e.target)) return
      if (typeof document !== 'undefined' && (hasOpenDialog(document) || hasOpenPopup(document))) return
      const redo = y || (z && e.shiftKey)
      const done = redo ? h.doRedo() : h.doUndo()
      if (done) e.preventDefault()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  // ── Pano işlemleri ────────────────────────────────────────────────────────────────────────────────────────────────

  const selectBoard = (id) => {
    if (!id || id === activeId || !allIds.includes(id)) return
    setRequested(id)
    setDragId(null); setOverId(null)
    setScopeEdit(null); setSettingsEditId(null); setCatalogOpen(false)
    const b = allBoards.find((x) => x.id === id)
    setAnnounce(b ? t('mydash.boards.selected', tabLabel(b)) : '')
  }

  const addBoard = (name, nextBody, message) => {
    if (!canEdit) return false
    if (boardsFull) { setNotice({ tone: 'warning', text: t('mydash.boards.full', MAX_DASHBOARDS) }); return false }
    const id = newBoardId([...allIds, ...knownIdsOf(prefs.dashboard)])
    const doc = buildDoc({ extras: [...parts.extras, { id, name, body: nextBody }], active: id })
    if (!saveDoc(doc, { boardId: id, body: nextBody })) return false
    setRequested(id)
    setEdit(true)
    setAnnounce(message)
    return true
  }

  const renameBoard = (name) => {
    if (!canEditBoard) return false
    const doc = activeId === MAIN_ID
      ? buildDoc({ mainName: name })
      : buildDoc({ extras: parts.extras.map((e) => (e.id === activeId ? { ...e, name } : e)) })
    if (!saveDoc(doc, { boardId: activeId })) return false
    setAnnounce(t('mydash.boards.renamed', name))
    return true
  }

  const currentBody = () => toDoc(list, settings)
  const namesOfOwn = () => ownBoards.map((b) => b.name || t('mydash.title'))

  const duplicateBoard = () => {
    const name = copyName(boardTitle(board), t('mydash.boards.copySuffix'), namesOfOwn())
    addBoard(name, currentBody(), t(isTeam ? 'mydash.team.copied' : 'mydash.boards.duplicated', name))
  }

  const moveActive = (dir) => {
    if (!canEditBoard || activeId === MAIN_ID) return
    const next = moveBoard(parts.extras, activeId, dir)
    if (next === parts.extras) return
    if (!saveDoc(buildDoc({ extras: next }), { boardId: activeId })) return
    setAnnounce(t('mydash.boards.moved', tabLabel(board), next.findIndex((e) => e.id === activeId) + 2, ownBoards.length))
  }

  const deleteBoard = async () => {
    if (!canEditBoard || activeId === MAIN_ID) return
    const name = tabLabel(board)
    const ok = await showConfirm({ title: t('mydash.boards.deleteTitle'), message: t('mydash.boards.deleteMsg', name),
      confirmText: t('mydash.boards.delete'), cancelText: t('dlg.cancel'), variant: 'danger' })
    if (!ok) return
    const gone = activeId
    if (!saveDoc(buildDoc({ extras: parts.extras.filter((e) => e.id !== gone), active: MAIN_ID }), { boardId: MAIN_ID })) return
    setRequested(MAIN_ID)
    setUndo((u) => {
      const past = { ...u.past }; const future = { ...u.future }
      delete past[gone]; delete future[gone]
      return { past, future }
    })
    setAnnounce(t('mydash.boards.deleted', name))
  }

  const exported = () => exportBoard(boardTitle(board), currentBody())
  const exportActive = () => {
    const data = exported()
    let ok = false
    try {
      ok = downloadBlob(exportFileName(data.name), new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
    } catch { ok = false }
    if (ok) setAnnounce(t('mydash.boards.exported', data.name))
    else setNotice({ tone: 'danger', text: t('mydash.boards.exportFailed') })
  }

  // Anlık görüntü (P-D): ekrandaki kutuların VERİSİ PDF / PNG olarak (ekranın birebir resmi değil). Veri tıklama anında
  // okunur, yazıcı tembel yüklenir (`importWithDeadline`); indirme başlamazsa başarı denmez.
  const gridWrapRef = useRef(null)
  const snapBusyRef = useRef(false)
  const [snapBusy, setSnapBusy] = useState(null)
  const downloadSnapshot = async (kind) => {
    if (snapBusyRef.current) return
    const root = gridWrapRef.current
    if (!root || !root.querySelector('[data-slot="mydash-widget"]')) { setNotice({ tone: 'warning', text: t('mydash.snap.empty') }); return }
    snapBusyRef.current = true
    setSnapBusy(kind)
    setAnnounce(t('mydash.snap.preparing'))
    try {
      const scopeLabel = typeof scope?.monitoring_all === 'boolean'
        ? t(scope.monitoring_all ? (scope.noc_operator ? 'mydash.scope.noc' : 'mydash.scope.all') : 'mydash.scope.teams') : ''
      const boardNote = isTeam
        ? [t('mydash.team.banner'), (board.publishedBy || board.publishedAt)
          ? t('mydash.team.publishedBy', board.publishedBy || t('mydash.team.someone'), board.publishedAt ? formatDate(board.publishedAt) : '—') : '']
          .filter(Boolean).join(' ')
        : ''
      const snap = buildSnapshot({ name: boardTitle(board), scopeLabel, boardNote, generatedAt: new Date().toISOString(), root })
      const mod = await importWithDeadline(() => import('./mydashSnapshotExport.js'))
      const ok = kind === 'png' ? await mod.exportSnapshotPng(snap, t) : await mod.exportSnapshotPdf(snap, t)
      if (ok) setAnnounce(t('mydash.snap.done', snap.name))
      else setNotice({ tone: 'danger', text: t('mydash.snap.downloadFailed') })
    } catch (e) {
      setNotice({ tone: 'danger', text: clientFailure(e, { fallback: t('mydash.snap.buildFailed'), chunk: t('mydash.snap.buildFailed') }).message })
    } finally {
      snapBusyRef.current = false
      setSnapBusy(null)
    }
  }

  const knownType = useCallback((type) => !!WIDGETS[type], [])
  const linkResult = useMemo(() => (importLink ? parseShareValue(importLink, knownType) : null), [importLink, knownType])
  const submitImport = ({ name, body: imported }) => addBoard(name, imported, t('mydash.boards.imported', name))
  const closeImport = () => { setDialog((d) => (d?.kind === 'import' ? null : d)); setImportLink(null) }

  const teamPublishOk = teamEnabled && team.canPublish && team.manageable.length > 0
  const publish = ({ teamId, name, version }) => api.mydash.publishTeamDashboard(teamId, { name, layout: currentBody(), version })
  const onPublished = (res, row) => {
    team.reload()
    setAnnounce(t('mydash.team.published', row?.team_name || t('mydash.wscope.teamUnnamed')))
  }

  const unpublish = async () => {
    if (!isTeam || !board.canManage) return
    const ok = await showConfirm({ title: t('mydash.team.unpublishTitle'), message: t('mydash.team.unpublishMsg', tabLabel(board)),
      confirmText: t('mydash.team.unpublish'), cancelText: t('dlg.cancel'), variant: 'danger' })
    if (!ok) return
    let res = null
    try { res = await api.mydash.unpublishTeamDashboard(board.teamId, board.version) } catch { res = null }
    if (res?.success || (Number(res?.status) === 404 && res?.code === 'TEAM_DASHBOARD_NOT_FOUND')) {
      team.reload()
      setRequested(MAIN_ID)
      setAnnounce(t('mydash.team.unpublished', tabLabel(board)))
      return
    }
    if (res?.code === 'CONCURRENT_MODIFICATION') {
      team.reload()
      setNotice({ tone: 'warning', text: t('mydash.team.unpublishConflict', res.published_by_name || t('mydash.team.someone')) })
      return
    }
    setNotice({ tone: 'danger', text: res?.error || t('mydash.team.unpublishFailed') })
  }

  // ── Kutu işlemleri ────────────────────────────────────────────────────────────────────────────────────────────────

  // Telefon düzeni düzenlenirken ayrı liste yoksa önce masaüstü sırası kopyalanır (sonra telefon kendi yolunda)
  const phoneBase = () => (phoneSeparate ? phoneIds : list.map((w) => w.id))
  const phoneList = () => phoneOrder(list, phoneBase())
  const applyPhone = (ids, message) => apply(list, message, { ...settings, phoneWidgets: ids })
  const hideOnPhone = (w) => applyPhone(phoneBase().filter((id) => id !== w.id), t('mydash.layout.hiddenDone', labelOf(w)))
  const showOnPhone = (w) => applyPhone([...phoneBase().filter((id) => id !== w.id), w.id], t('mydash.layout.shownDone', labelOf(w)))
  // Yeni eklenen kutu: ayrı telefon listesi varken (masaüstünde de, telefonda da eklense) telefon listesinin sonuna da eklenir
  // (inceleme 2026-12-24); liste PHONE_IDS_MAX'ı aşmaz — sığmayan yeni kutu telefonda gizli bölümde durur
  const withNewOnPhone = (next) => {
    if (!phoneSeparate) return settings
    const old = new Set(list.map((w) => w.id))
    const added = next.filter((w) => !old.has(w.id)).map((w) => w.id)
    return { ...settings, phoneWidgets: [...phoneIds, ...added].slice(0, PHONE_IDS_MAX) }
  }

  const move = (w, dir) => {
    if (isPhone) {
      const next = moveWidget(phoneList(), w.id, dir, isVisible)
      const vis = visibleWidgets(next, canView)
      applyPhone(next.map((x) => x.id), t('mydash.moved', labelOf(w), vis.findIndex((x) => x.id === w.id) + 1, vis.length))
      return
    }
    const next = moveWidget(list, w.id, dir, isVisible)
    const pos = visibleWidgets(next, canView).findIndex((x) => x.id === w.id) + 1
    apply(next, t('mydash.moved', labelOf(w), pos, shown.length))
  }

  const copyDesktop = async () => {
    if (!canEditBoard) return
    const ok = await showConfirm({ title: t('mydash.layout.copyTitle'), message: t('mydash.layout.copyMsg'),
      confirmText: t('mydash.layout.copyDesktop'), cancelText: t('dlg.cancel'), variant: 'warning' })
    if (!ok) return
    apply(list, t('mydash.layout.copyDone'), { ...settings, phoneWidgets: null })
  }

  const setRange = (v) => {
    if (!v) return
    const r = DASH_RANGES.includes(v) ? v : null
    if (r === settings.range) return
    apply(list, t('mydash.dash.rangeSet', t(RANGE_LABEL[r || 'auto'])), { ...settings, range: r })
  }

  const setRefresh = (sec) => {
    if (!REFRESH_SECS.includes(sec) || sec === settings.refreshSec) return
    apply(list, t('mydash.dash.refreshSet', t(REFRESH_LABEL[sec])), { ...settings, refreshSec: sec })
  }

  const submitSettings = (patch) => {
    const w = list.find((x) => x.id === settingsEditId)
    setSettingsEditId(null)
    if (!w) return
    const next = setWidgetSettings(list, w.id, patch)
    apply(next, t('mydash.wset.saved', labelOf(next.find((x) => x.id === w.id) || w)))
  }

  const reset = async () => {
    if (!canEditBoard) return
    const ok = await showConfirm({ title: t('mydash.resetTitle'), message: t('mydash.resetMsg'),
      confirmText: t('mydash.reset'), cancelText: t('dlg.cancel'), variant: 'warning' })
    if (!ok) return
    // Sıfırlama kişiselleştirme göndermez: önceki kaydın "düşürüldü mü" denetimi ve bandı bırakılır. İlk pano belgeden düşer
    // (sunucunun varsayılan düzeni); ek pano varsayılan kutularla yeniden kurulur.
    const nextBody = activeId === MAIN_ID ? null : toDoc(defaultLayout(canView), null)
    if (!commitBody(activeId, nextBody, { label: t('mydash.reset') })) return
    sentRef.current = sentRef.current?.boards ? sentRef.current : null
    setLostKinds([])
    setScopeLostShown(false)
    setAnnounce(t('mydash.resetDone'))
  }

  const add = (type) => {
    // Panoda zaten olan kapsamlı tür: aynı türün kapsamlı bir kopyası — önce kapsam seçilir (R3)
    if (list.some((w) => w.type === type) && scopeCaps(type)) { setCatalogOpen(false); setScopeEdit({ mode: 'add', type }); return }
    const next = addWidget(list, type)
    apply(next, t('mydash.added', titleOf(type)), withNewOnPhone(next))
  }

  const submitScope = (sc) => {
    if (!scopeEdit) return false
    if (scopeEdit.mode === 'add') {
      const next = addWidget(list, scopeEdit.type, sc)
      if (next === list) return false
      apply(next, t('mydash.added', titleOf(scopeEdit.type)), withNewOnPhone(next))
    } else {
      const w = list.find((x) => x.id === scopeEdit.id)
      const next = setWidgetScope(list, scopeEdit.id, sc)
      if (next === list && w) return false
      if (w) apply(next, t(sc ? 'mydash.wscope.applied' : 'mydash.wscope.cleared', labelOf(w)))
    }
    setScopeEdit(null)
    return true
  }

  const scopeProps = (w) => {
    const sc = widgetScope(w)
    return sc ? {
      scope: sc,
      scopeChips: scopeChipsOf(sc, { t, teamNames: scopeTeams.names, teamsState: scopeTeams.state, visibleIds: visibleTeamIds }),
    } : {}
  }

  // 7/24 komuta düzeni: tek tıkla hazır yerleşim (onaylı — mevcut düzen değişir; çizilemeyen kutular korunur)
  const applyPreset = async (preset = NOC_PRESET, keys = 'mydash.preset') => {
    if (!canEditBoard) return
    const ok = await showConfirm({ title: t(keys + '.confirmTitle'), message: t('mydash.preset.confirmMsg'),
      confirmText: t('mydash.preset.apply'), cancelText: t('dlg.cancel'), variant: 'warning' })
    if (!ok) return
    // Hazır düzen yerleşimi değiştirir: telefon da yeni düzeni izler (ayrı telefon listesi bırakılır)
    apply(presetLayout(preset, list, canView), t(keys + '.done'), { ...settings, phoneWidgets: null })
    setCatalogOpen(false)
  }

  const dndFor = (w) => {
    if (!editOn || coarse) return null
    return {
      dragging: dragId === w.id,
      over: !!dragId && dragId !== w.id && overId === w.id,
      onDragStart: (e) => {
        setDragId(w.id)
        try { e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', w.id) } catch { /* jsdom */ }
      },
      onDragEnd: () => { setDragId(null); setOverId(null) },
      onDragOver: (e) => {
        if (!dragId || dragId === w.id) return
        e.preventDefault()
        try { e.dataTransfer.dropEffect = 'move' } catch { /* jsdom */ }
        if (overId !== w.id) setOverId(w.id)
      },
      onDragLeave: () => { if (overId === w.id) setOverId(null) },
      onDrop: (e) => {
        e.preventDefault()
        let from = dragId
        try { from = from || e.dataTransfer.getData('text/plain') } catch { /* jsdom */ }
        setDragId(null); setOverId(null)
        if (!from || from === w.id) return
        const base = isPhone ? phoneList() : list
        const next = moveWidgetTo(base, from, w.id)
        const moved = next.find((x) => x.id === from)
        const vis = visibleWidgets(next, canView)
        const msg = moved ? t('mydash.moved', labelOf(moved), vis.findIndex((x) => x.id === from) + 1, vis.length) : null
        if (isPhone) applyPhone(next.map((x) => x.id), msg)
        else apply(next, msg)
      },
    }
  }

  // Yetkiler gelmeden görünür kutu yoksa "pano boş" DENMEZ (bilinmiyor ≠ boş) — yükleniyor gösterilir; yetkiler
  // OKUNAMADIYSA sonsuz "yükleniyor" yerine hata + yeniden dene (inceleme 4)
  const permsUnavailable = !permsLoaded && permsFailed
  const loadingPrefs = prefs.status === 'loading' || (!permsLoaded && !permsFailed && shown.length === 0) || teamPending
  const editHint = isTeam ? t('mydash.team.readOnly') : !permsLoaded ? t('mydash.editUnavailablePerms') : t('mydash.editUnavailable')
  // Yeniden dene geri bildirim verir (inceleme 4): istek sürerken düğme meşgul — yine başarısız olursa "hiçbir şey olmadı" gibi durmaz
  const retryPerms = () => {
    if (retryingPerms) return
    setRetryingPerms(true)
    Promise.resolve().then(() => refreshPerms()).catch(() => {}).finally(() => setRetryingPerms(false))
  }

  const multiBoard = allBoards.length > 1
  const ownIndex = parts.extras.findIndex((e) => e.id === activeId)
  const menuItem = 'whitespace-normal [overflow-wrap:anywhere]'
  const snapReady = !snapBusy && !loadingPrefs && !tv && gridShown.length > 0

  const boardsMenu = (
    <DropdownMenu modal={false}>
      <DropdownMenuTrigger asChild>
        <Button type="button" variant="outline" className="pointer-coarse:h-10" disabled={loadingPrefs}
          aria-label={t('mydash.boards.menuAria', tabLabel(board))} data-slot="mydash-boards-menu">
          <FolderPlus aria-hidden="true" /> {t('mydash.boards.menu')} <ChevronDown aria-hidden="true" />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" collisionPadding={8} className="z-(--z-menu) max-w-[min(22rem,calc(100vw-2rem))]"
        data-slot="mydash-boards-menu-content">
        <DropdownMenuLabel className={menuItem}>{tabLabel(board)}</DropdownMenuLabel>
        <DropdownMenuSeparator />
        <DropdownMenuItem className={menuItem} disabled={!canEdit || boardsFull} onSelect={() => setDialog({ kind: 'new' })} data-action="board-new">
          <Plus aria-hidden="true" /> {t('mydash.boards.newTitle')}
        </DropdownMenuItem>
        {!isTeam && (
          <>
            <DropdownMenuItem className={menuItem} disabled={!canEdit} onSelect={() => setDialog({ kind: 'rename' })} data-action="board-rename">
              <Pencil aria-hidden="true" /> {t('mydash.boards.rename')}
            </DropdownMenuItem>
            <DropdownMenuItem className={menuItem} disabled={!canEdit || boardsFull} onSelect={duplicateBoard} data-action="board-duplicate">
              <CopyPlus aria-hidden="true" /> {t('mydash.boards.duplicate')}
            </DropdownMenuItem>
            {activeId !== MAIN_ID && (
              <>
                <DropdownMenuItem className={menuItem} disabled={!canEdit || ownIndex <= 0} onSelect={() => moveActive(-1)} data-action="board-move-left">
                  <ArrowLeft aria-hidden="true" /> {t('mydash.boards.moveLeft')}
                </DropdownMenuItem>
                <DropdownMenuItem className={menuItem} disabled={!canEdit || ownIndex >= parts.extras.length - 1} onSelect={() => moveActive(1)}
                  data-action="board-move-right">
                  <ArrowRight aria-hidden="true" /> {t('mydash.boards.moveRight')}
                </DropdownMenuItem>
                <DropdownMenuItem className={menuItem} variant="destructive" disabled={!canEdit} onSelect={deleteBoard} data-action="board-delete">
                  <Trash2 aria-hidden="true" /> {t('mydash.boards.delete')}
                </DropdownMenuItem>
              </>
            )}
          </>
        )}
        {isTeam && (
          <DropdownMenuItem className={menuItem} disabled={!canEdit || boardsFull} onSelect={duplicateBoard} data-action="team-copy">
            <CopyPlus aria-hidden="true" /> {t('mydash.team.copy')}
          </DropdownMenuItem>
        )}
        <DropdownMenuSeparator />
        <DropdownMenuItem className={menuItem} onSelect={exportActive} data-action="board-export">
          <Download aria-hidden="true" /> {t('mydash.boards.export')}
        </DropdownMenuItem>
        <DropdownMenuItem className={menuItem} disabled={!snapReady} onSelect={() => downloadSnapshot('pdf')} data-action="board-snapshot-pdf"
          aria-busy={snapBusy === 'pdf' || undefined}>
          <FileDown aria-hidden="true" /> {t('mydash.snap.pdf')}
        </DropdownMenuItem>
        <DropdownMenuItem className={menuItem} disabled={!snapReady} onSelect={() => downloadSnapshot('png')} data-action="board-snapshot-png"
          aria-busy={snapBusy === 'png' || undefined}>
          <ImageDown aria-hidden="true" /> {t('mydash.snap.png')}
        </DropdownMenuItem>
        <DropdownMenuItem className={menuItem} onSelect={() => setDialog({ kind: 'share' })} data-action="board-share">
          <Link2 aria-hidden="true" /> {t('mydash.boards.share')}
        </DropdownMenuItem>
        <DropdownMenuItem className={menuItem} disabled={!canEdit} onSelect={() => setDialog({ kind: 'import' })} data-action="board-import">
          <Upload aria-hidden="true" /> {t('mydash.boards.import')}
        </DropdownMenuItem>
        {!isTeam && teamPublishOk && (
          <>
            <DropdownMenuSeparator />
            <DropdownMenuItem className={menuItem} onSelect={() => setDialog({ kind: 'publish' })} data-action="team-publish">
              <Send aria-hidden="true" /> {t('mydash.team.publish')}
            </DropdownMenuItem>
          </>
        )}
        {isTeam && board.canManage && (
          <>
            <DropdownMenuSeparator />
            <DropdownMenuItem className={menuItem} variant="destructive" onSelect={unpublish} data-action="team-unpublish">
              <Trash2 aria-hidden="true" /> {t('mydash.team.unpublish')}
            </DropdownMenuItem>
          </>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  )

  return (
    <DashRangeContext.Provider value={settings.range}>
    <DashPollContext.Provider value={pollMs}>
    <div className="tab-content active" data-slot="mydash-page" data-edit={editOn ? 'on' : 'off'} data-layout={isPhone ? 'phone' : 'desktop'}
      data-board={activeId} data-board-kind={board.kind}>
      <PageHeader icon={LayoutGrid} title={boardTitle(board)} description={t('mydash.desc')}
        // Görüş kapsamı (2026-10-13, kullanıcı isteği: 7/24 ekibi tüm sistemleri görür) — kutular bu kapsamı okur
        meta={typeof scope?.monitoring_all === 'boolean' ? (
          <span data-slot="mydash-scope" data-scope={scope.monitoring_all ? 'all' : 'teams'}
            title={t(scope.monitoring_all ? (scope.noc_operator ? 'mydash.scope.nocHint' : 'mydash.scope.allHint') : 'mydash.scope.teamsHint')}
            className="inline-flex items-center gap-1 rounded-md border border-border bg-muted px-1.5 py-0.5 font-medium text-foreground">
            {scope.monitoring_all ? <Building2 className="size-3.5" aria-hidden="true" /> : <Users className="size-3.5" aria-hidden="true" />}
            {t(scope.monitoring_all ? (scope.noc_operator ? 'mydash.scope.noc' : 'mydash.scope.all') : 'mydash.scope.teams')}
          </span>
        ) : null}
        actions={(
          <div className="flex flex-wrap items-center gap-2">
            <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={() => setRefreshKey((k) => k + 1)} data-slot="mydash-refresh">
              <RefreshCw aria-hidden="true" /> {t('mydash.refresh')}
            </Button>
            {editOn && (
              <>
                <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={() => setCatalogOpen(true)}
                  disabled={!addable.length || list.length >= MAX_WIDGETS} data-slot="mydash-add">
                  <Plus aria-hidden="true" /> {t('mydash.add')}
                </Button>
                <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={reset} data-slot="mydash-reset">
                  <RotateCcw aria-hidden="true" /> {t('mydash.reset')}
                </Button>
              </>
            )}
            {undoEntry && (
              <Button type="button" variant="outline" className="h-auto min-h-9 max-w-full whitespace-normal text-left [overflow-wrap:anywhere] pointer-coarse:min-h-10"
                onClick={doUndo} aria-label={t('mydash.undo.button', undoEntry.label)} title={t('mydash.undo.button', undoEntry.label)}
                data-slot="mydash-undo">
                <Undo2 aria-hidden="true" /> {t('mydash.undo.undo')}
              </Button>
            )}
            {redoEntry && (
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={doRedo}
                aria-label={t('mydash.undo.redo', redoEntry.label)} title={t('mydash.undo.redo', redoEntry.label)} data-slot="mydash-redo">
                <Redo2 aria-hidden="true" /> {t('mydash.undo.redoShort')}
              </Button>
            )}
            {boardsMenu}
            <Button type="button" variant={editOn ? 'default' : 'outline'} className="pointer-coarse:h-10" disabled={!canEditBoard}
              title={canEditBoard ? undefined : editHint} aria-pressed={editOn}
              onClick={() => { setEdit((v) => !v); setAnnounce('') }} data-slot="mydash-edit">
              {editOn ? <Check aria-hidden="true" /> : <Pencil aria-hidden="true" />} {editOn ? t('mydash.done') : t('mydash.edit')}
            </Button>
            <Button type="button" className="pointer-coarse:h-10" onClick={() => { setEdit(false); setTv(true) }} disabled={!tvBoards.length} data-slot="mydash-tv-open">
              <Tv aria-hidden="true" /> {t('mydash.tv.open')}
            </Button>
          </div>
        )} />

      <p className="sr-only" aria-live="polite" data-slot="mydash-announce">{announce}</p>

      {undoEntry && (
        <p className="mb-3 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-undo-last">
          {t('mydash.undo.last', undoEntry.label)}
        </p>
      )}

      {notice && (
        <div data-slot="mydash-board-notice" data-tone={notice.tone} className="mb-3">
          <AlertBanner tone={notice.tone} className="mb-0" onDismiss={() => setNotice(null)} dismissLabel={t('mydash.close')}>{notice.text}</AlertBanner>
        </div>
      )}

      {sizeRefused && (
        <div data-slot="mydash-size-refused" className="mb-3">
          <AlertBanner tone="warning" className="mb-0" onDismiss={() => setSizeRefused(false)} dismissLabel={t('mydash.close')}>
            {t('mydash.boards.sizeRefused')}
          </AlertBanner>
        </div>
      )}

      {saveRejected && (
        <div data-slot="mydash-save-rejected" className="mb-3">
          <AlertBanner tone="warning" className="mb-0" onDismiss={() => setSaveRejected(false)} dismissLabel={t('mydash.close')}>
            {t('mydash.boards.saveRejected')}
          </AlertBanner>
        </div>
      )}

      {boardsLostShown && (
        <div data-slot="mydash-boards-lost" className="mb-3">
          <AlertBanner tone="warning" className="mb-0">{t('mydash.boards.lost')}</AlertBanner>
        </div>
      )}

      {scopeLostShown && (
        <div data-slot="mydash-scope-lost" className="mb-3">
          <AlertBanner tone="warning" className="mb-0">{t('mydash.wscope.lost')}</AlertBanner>
        </div>
      )}

      {lostKinds.length > 0 && (
        <div data-slot="mydash-settings-lost" className="mb-3">
          <AlertBanner tone="warning" className="mb-0">{t('mydash.lost.body', lostKinds.map((k) => t(LOST_LABEL[k])).join(', '))}</AlertBanner>
        </div>
      )}

      <Tabs value={activeId} onValueChange={selectBoard} className="gap-3" data-slot="mydash-boards">
        {multiBoard && (
          <>
            <div className="sm:hidden" data-slot="mydash-board-select-wrap">
              <label htmlFor={boardSelectId} className="sr-only">{t('mydash.boards.selectLabel')}</label>
              <NativeSelect id={boardSelectId} value={activeId} onChange={(e) => selectBoard(e.target.value)} className="w-full pointer-coarse:h-10"
                data-slot="mydash-board-select">
                {allBoards.map((b) => <NativeSelectOption key={b.id} value={b.id}>{tabLabel(b)}</NativeSelectOption>)}
              </NativeSelect>
            </div>
            <TabsList aria-label={t('mydash.boards.tabsLabel')}
              className="hidden h-auto w-full flex-wrap justify-start gap-1 sm:flex group-data-[orientation=horizontal]/tabs:h-auto"
              data-slot="mydash-board-tabs">
              {allBoards.map((b) => (
                <TabsTrigger key={b.id} value={b.id} data-slot="mydash-board-tab" data-board={b.id} data-kind={b.kind}
                  className="h-auto min-h-8 max-w-full flex-none whitespace-normal text-left [overflow-wrap:anywhere] pointer-coarse:min-h-10">
                  {b.kind === 'team' && <Users aria-hidden="true" />}
                  <span className="min-w-0">{tabLabel(b)}</span>
                </TabsTrigger>
              ))}
            </TabsList>
          </>
        )}
        <TabsContent value={activeId} className="min-w-0"
          {...(multiBoard ? {} : { role: undefined, 'aria-labelledby': undefined, tabIndex: undefined })}>

      {isTeam && (
        <div data-slot="mydash-team-banner" className="mb-3">
          {/* Düğmeler metnin ALTINDA (telefonda yan yana dar sütun metni harf harf kırıyordu) */}
          <AlertBanner tone="info" className="mb-0" icon={Users} title={tabLabel(board)}>
            <span className="block [overflow-wrap:anywhere]">{t('mydash.team.banner')}</span>
            {(board.publishedBy || board.publishedAt) && (
              <span className="mt-1 block text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-team-published">
                {t('mydash.team.publishedBy', board.publishedBy || t('mydash.team.someone'), board.publishedAt ? formatDate(board.publishedAt) : '—')}
              </span>
            )}
            <span className="mt-1 block text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.team.readOnly')}</span>
            <span className="mt-2 flex flex-wrap gap-2">
              <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={duplicateBoard}
                disabled={!canEdit || boardsFull} data-slot="mydash-team-copy">
                <CopyPlus aria-hidden="true" /> {t('mydash.team.copy')}
              </Button>
              {board.canManage && (
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={unpublish} data-slot="mydash-team-unpublish">
                  <Trash2 aria-hidden="true" /> {t('mydash.team.unpublish')}
                </Button>
              )}
            </span>
          </AlertBanner>
        </div>
      )}

      {!loadingPrefs && shown.length > 0 && (
        // Pano ayarları (P-C): dönem — yalnız ucu aralık alan kutular izler, sayfa hangileri olduğunu söyler — ve yenileme sıklığı
        <div className="@container mb-3" data-slot="mydash-settings">
          <div className="flex min-w-0 flex-col gap-3 rounded-lg border border-border bg-card p-3 @3xl:flex-row @3xl:items-start @3xl:justify-between">
            <div className="flex min-w-0 flex-col gap-1.5">
              <span id={rangeLabelId} className="text-sm font-medium">{t('mydash.dash.range')}</span>
              <ToggleGroup type="single" variant="outline" size="sm" value={settings.range || 'auto'} onValueChange={setRange}
                disabled={!canEditBoard} aria-labelledby={rangeLabelId} className="flex-wrap" data-slot="mydash-range">
                {['auto', ...DASH_RANGES].map((r) => (
                  <ToggleGroupItem key={r} value={r} className="h-8 px-2.5 text-xs font-semibold pointer-coarse:h-10 pointer-coarse:min-w-10"
                    data-value={r}>
                    {t(RANGE_LABEL[r])}
                  </ToggleGroupItem>
                ))}
              </ToggleGroup>
              <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-range-note">
                {rangeFollowerNames.length ? t('mydash.dash.rangeFollows', rangeFollowerNames.join(', ')) : t('mydash.dash.rangeNone')}
              </p>
            </div>
            <div className="flex min-w-0 flex-col gap-1.5 @3xl:max-w-xs">
              <label htmlFor={refreshId} className="text-sm font-medium">{t('mydash.dash.refresh')}</label>
              <NativeSelect id={refreshId} value={String(settings.refreshSec)} disabled={!canEditBoard}
                onChange={(e) => setRefresh(Number(e.target.value))} data-slot="mydash-refresh-interval">
                {REFRESH_SECS.map((s) => <NativeSelectOption key={s} value={String(s)}>{t(REFRESH_LABEL[s])}</NativeSelectOption>)}
              </NativeSelect>
              <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.dash.refreshHint')}</p>
            </div>
          </div>
        </div>
      )}

      {editOn && (
        <p className="mb-3 text-sm text-muted-foreground" data-slot="mydash-edit-hint">
          {coarse ? t('mydash.editHintTouch') : t('mydash.editHint')}
        </p>
      )}

      {editOn && (
        // Hangi düzen düzenleniyor (P-C): telefonda telefon düzeni, aksi masaüstü; ad / eşik / renkli panel ikisinde ortak
        <div className="mb-3" data-slot="mydash-layout-mode" data-mode={isPhone ? 'phone' : 'desktop'} data-separate={phoneSeparate ? 'true' : 'false'}>
          <AlertBanner tone="info" className="mb-0" icon={isPhone ? Smartphone : LayoutGrid}
            title={t(isPhone ? 'mydash.layout.phone' : 'mydash.layout.desktop')}>
            <span className="block">
              {t(isPhone ? (phoneSeparate ? 'mydash.layout.phoneSeparate' : 'mydash.layout.phoneSame')
                : (phoneSeparate ? 'mydash.layout.desktopSeparate' : 'mydash.layout.desktopSame'))}
            </span>
            {isPhone && phoneSeparate && (
              // Telefonda dar ekran: düğme metnin ALTINDA (yan sütunda metni sıkıştırmasın)
              <Button type="button" variant="outline" size="sm" className="mt-2 pointer-coarse:h-10" onClick={copyDesktop} disabled={!canEditBoard}
                data-slot="mydash-copy-desktop">
                <Copy aria-hidden="true" /> {t('mydash.layout.copyDesktop')}
              </Button>
            )}
          </AlertBanner>
        </div>
      )}

      {permsUnavailable && shown.length > 0 && (
        <div data-slot="mydash-perms-failed" className="mb-3">
          <AlertBanner tone="warning" className="mb-0"
            actions={<Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={retryPerms}
              disabled={retryingPerms} aria-busy={retryingPerms || undefined}>
              <RotateCcw aria-hidden="true" className={retryingPerms ? 'animate-spin' : undefined} /> {t('hist.retry')}</Button>}>
            {t('mydash.permsFailedBody')}
          </AlertBanner>
        </div>
      )}

      {loadingPrefs ? (
        <LoadingBlock label={t('mydash.loading')} />
      ) : permsUnavailable && shown.length === 0 ? (
        <div data-slot="mydash-perms-failed">
          <StatusBlock tone="danger" icon={LayoutGrid} title={t('mydash.permsFailed')} description={t('mydash.permsFailedBody')}
            actions={<Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={retryPerms} disabled={retryingPerms} aria-busy={retryingPerms || undefined}>
              <RotateCcw aria-hidden="true" className={retryingPerms ? 'animate-spin' : undefined} /> {t('hist.retry')}</Button>} />
        </div>
      ) : shown.length === 0 ? (
        <StatusBlock icon={LayoutGrid} title={t('mydash.emptyTitle')} description={t('mydash.emptyBody')}
          actions={canEditBoard ? (
            <>
              <Button type="button" className="pointer-coarse:h-10" onClick={() => { setEdit(true); setCatalogOpen(true) }} disabled={!addable.length}>
                <Plus aria-hidden="true" /> {t('mydash.add')}
              </Button>
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={reset}><RotateCcw aria-hidden="true" /> {t('mydash.reset')}</Button>
            </>
          ) : null} />
      ) : tv ? null : isPhone && gridShown.length === 0 ? (
        // Telefon düzeninde bütün kutular gizlenmiş (P-C): boş pano değil — masaüstü düzeni kopyalanabilir
        <div data-slot="mydash-phone-empty">
          <StatusBlock icon={Smartphone} title={t('mydash.layout.phoneEmptyTitle')} description={t('mydash.layout.phoneEmptyBody')}
            actions={canEditBoard ? (
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={copyDesktop} data-slot="mydash-copy-desktop">
                <Copy aria-hidden="true" /> {t('mydash.layout.copyDesktop')}
              </Button>
            ) : null} />
        </div>
      ) : (
        // TV kipi açıkken altındaki ızgara çizilmez: her kutu iki kez yoklanmasın (2026-10-12). Pano değişince ızgara yeniden
        // kurulur (aynı kimlikli kutular panolar arasında durumunu taşımasın)
        <div key={activeId} ref={gridWrapRef} className="@container" data-slot="mydash-grid-wrap">
          <div className="grid grid-flow-row-dense grid-cols-1 gap-4 @2xl:grid-cols-2 @4xl:grid-cols-3 @7xl:grid-cols-4" data-slot="mydash-grid">
            {gridShown.map((w, i) => {
              const def = WIDGETS[w.type]
              if (!def) return null
              const C = def.Component
              const frame = {
                widget: w, edit: editOn, tv: false, phone: isPhone, canPrev: i > 0, canNext: i < gridShown.length - 1,
                onMove: (dir) => move(w, dir),
                onResize: (size) => apply(resizeWidget(list, w.id, size), t('mydash.resized', labelOf(w), t('mydash.size.' + size))),
                // Telefonda "kaldır" kutuyu yalnız telefonda gizler (masaüstünde kalır); masaüstünde kaldırma telefondan da kaldırır
                onRemove: isPhone ? () => hideOnPhone(w) : () => apply(removeWidget(list, w.id), t('mydash.removed', labelOf(w))),
                onStyle: (style) => apply(setWidgetStyle(list, w.id, style), t(style ? 'mydash.styleOn' : 'mydash.styleOff', labelOf(w))),
                onSettings: () => setSettingsEditId(w.id),
                stat: w.style === 'stat',
                dnd: dndFor(w),
                onScope: scopeCaps(w.type) ? () => setScopeEdit({ mode: 'edit', id: w.id }) : undefined,
                ...scopeProps(w),
              }
              return <C key={w.id} frame={frame} refreshKey={refreshKey} />
            })}
          </div>
        </div>
      )}

      {editOn && isPhone && hiddenOnPhone.length > 0 && !tv && (
        <section className="mt-4" data-slot="mydash-phone-hidden">
          <h3 className="mb-1 text-sm font-semibold">{t('mydash.layout.hiddenTitle', hiddenOnPhone.length)}</h3>
          <p className="mb-2 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.layout.hiddenHint')}</p>
          <ItemGroup className="gap-2">
            {hiddenOnPhone.map((w) => (
              <Item key={w.id} variant="outline" className="flex-wrap" data-slot="mydash-phone-hidden-item" data-type={w.type}>
                <ItemContent className="min-w-[10rem]">
                  <ItemTitle className="[overflow-wrap:anywhere]">{labelOf(w)}</ItemTitle>
                </ItemContent>
                <ItemActions>
                  <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" onClick={() => showOnPhone(w)}
                    disabled={!canEditBoard} aria-label={t('mydash.layout.showPhoneAria', labelOf(w))} data-slot="mydash-phone-show">
                    <Eye aria-hidden="true" /> {t('mydash.layout.showPhone')}
                  </Button>
                </ItemActions>
              </Item>
            ))}
          </ItemGroup>
        </section>
      )}
        </TabsContent>
      </Tabs>

      {catalogOpen && (
        <ModalShell open onClose={() => setCatalogOpen(false)} title={t('mydash.catalogTitle')} icon={Plus} size="lg" scrollBody
          footer={<Button type="button" variant="outline" onClick={() => setCatalogOpen(false)}>{t('mydash.close')}</Button>}>
          <div data-slot="mydash-catalog">
            {presetAvailable && (
              <Item variant="muted" className="mb-4 flex-wrap" data-slot="mydash-preset">
                <ItemMedia variant="icon"><RadioTower aria-hidden="true" /></ItemMedia>
                <ItemContent className="min-w-[12rem]">
                  <ItemTitle className="[overflow-wrap:anywhere]">{t('mydash.preset.title')}</ItemTitle>
                  <ItemDescription className="line-clamp-none [overflow-wrap:anywhere]">{t('mydash.preset.desc')}</ItemDescription>
                </ItemContent>
                <ItemActions>
                  <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" onClick={() => applyPreset()} disabled={!canEditBoard}
                    aria-label={`${t('mydash.preset.apply')}: ${t('mydash.preset.title')}`} data-slot="mydash-preset-apply">
                    {t('mydash.preset.apply')}
                  </Button>
                </ItemActions>
              </Item>
            )}
            {statWallAvailable && (
              <Item variant="muted" className="mb-4 flex-wrap" data-slot="mydash-preset-stat">
                <ItemMedia variant="icon"><Palette aria-hidden="true" /></ItemMedia>
                <ItemContent className="min-w-[12rem]">
                  <ItemTitle className="[overflow-wrap:anywhere]">{t('mydash.statWall.title')}</ItemTitle>
                  <ItemDescription className="line-clamp-none [overflow-wrap:anywhere]">{t('mydash.statWall.desc')}</ItemDescription>
                </ItemContent>
                <ItemActions>
                  <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" onClick={() => applyPreset(STAT_PRESET, 'mydash.statWall')}
                    disabled={!canEditBoard} aria-label={`${t('mydash.preset.apply')}: ${t('mydash.statWall.title')}`} data-slot="mydash-preset-stat-apply">
                    {t('mydash.preset.apply')}
                  </Button>
                </ItemActions>
              </Item>
            )}
            <p className="mb-3 text-sm text-muted-foreground">{t('mydash.catalogHint')}</p>
            {addable.length === 0 ? (
              <p className="m-0 text-sm text-muted-foreground" data-slot="mydash-catalog-empty">{t('mydash.catalogEmpty')}</p>
            ) : (
              [['widgets', addableWidgets], ['stats', addableStats]].filter(([, types]) => types.length > 0).map(([group, types]) => (
                <section key={group} className="mb-4 last:mb-0" data-slot="mydash-catalog-group" data-group={group}>
                  <h3 className="mb-1 text-sm font-semibold">{t('mydash.catalogGroup.' + group)}</h3>
                  <p className="mb-2 text-xs text-muted-foreground">{t('mydash.catalogGroup.' + group + 'Hint')}</p>
                  <ItemGroup className="gap-2">
                    {types.map((type) => {
                      const Icon = WIDGETS[type]?.Icon
                      const scopedCopy = !!scopeCaps(type) && list.some((w) => w.type === type)
                      return (
                        <Item key={type} variant="outline" data-slot="mydash-catalog-item" data-type={type} className="flex-wrap">
                          {Icon && <ItemMedia variant="icon"><Icon aria-hidden="true" /></ItemMedia>}
                          <ItemContent className="min-w-[12rem]">
                            <ItemTitle className="[overflow-wrap:anywhere]">{titleOf(type)}</ItemTitle>
                            <ItemDescription className="line-clamp-none [overflow-wrap:anywhere]">{t('mydash.wd.' + type)}</ItemDescription>
                          </ItemContent>
                          <ItemActions>
                            <Button type="button" size="sm" className="pointer-coarse:h-10" onClick={() => add(type)}
                              disabled={list.length >= MAX_WIDGETS} data-scoped-copy={scopedCopy || undefined}
                              aria-label={t(scopedCopy ? 'mydash.wscope.addCopyAria' : 'mydash.addOne', titleOf(type))}>
                              {scopedCopy ? <Filter aria-hidden="true" /> : <Plus aria-hidden="true" />} {t(scopedCopy ? 'mydash.wscope.addCopy' : 'mydash.addShort')}
                            </Button>
                          </ItemActions>
                        </Item>
                      )
                    })}
                  </ItemGroup>
                </section>
              ))
            )}
          </div>
        </ModalShell>
      )}

      {scopeEdit && (() => {
        const w = scopeEdit.mode === 'edit' ? list.find((x) => x.id === scopeEdit.id) : null
        const type = w ? w.type : scopeEdit.type
        if (!type) return null
        return (
          <ScopeDialog type={type} title={w ? labelOf(w) : titleOf(type)} mode={scopeEdit.mode} initial={w ? widgetScope(w) : null}
            teamOptions={scopeTeams.options} teamsLoading={scopeTeams.state === 'loading'} teamsFailed={scopeTeams.state === 'failed'}
            onRetryTeams={scopeTeams.retry} onSubmit={submitScope} onClose={() => setScopeEdit(null)} />
        )
      })()}

      {settingsEditId && (() => {
        const w = list.find((x) => x.id === settingsEditId)
        return w ? <WidgetSettingsDialog widget={w} onSubmit={submitSettings} onClose={() => setSettingsEditId(null)} /> : null
      })()}

      {dialog?.kind === 'new' && (
        <BoardNameDialog title={t('mydash.boards.newTitle')} confirmText={t('mydash.boards.create')}
          onSubmit={(name) => addBoard(name, { v: 1, widgets: [] }, t('mydash.boards.created', name))} onClose={() => setDialog(null)} />
      )}
      {dialog?.kind === 'rename' && (
        <BoardNameDialog title={t('mydash.boards.renameTitle')} initial={boardTitle(board)} confirmText={t('mydash.boards.rename')}
          onSubmit={renameBoard} onClose={() => setDialog(null)} />
      )}
      {importOpen && (
        <ImportDialog key={dialog?.kind === 'import' ? 'file' : 'link'} linkResult={dialog?.kind === 'import' ? null : linkResult}
          knownType={knownType} full={boardsFull}
          teamCheck={{ state: scopeTeams.state, visible: visibleTeamIds || new Set() }}
          onSubmit={submitImport} onClose={closeImport} />
      )}
      {dialog?.kind === 'share' && (
        <ShareDialog exported={exported()} onExport={() => { exportActive(); setDialog(null) }} onClose={() => setDialog(null)} />
      )}
      {dialog?.kind === 'publish' && (
        <PublishDialog boardName={boardTitle(board)} body={currentBody()} manageable={team.manageable} onPublish={publish}
          onDone={onPublished} onStale={team.reload} onClose={() => setDialog(null)} />
      )}

      {tv && <MyDashTv widgets={shown} boards={tvBoards} currentId={activeId} refreshKey={refreshKey} onExit={() => setTv(false)}
        permsFailed={permsUnavailable} onRetryPerms={retryPerms} scopeOf={scopeProps} />}
    </div>
    </DashPollContext.Provider>
    </DashRangeContext.Provider>
  )
}


/**
 * Kapsam takım adları ve seçici seçenekleri (R3): yalnız gerektiğinde (kapsamlı kutu var ya da kapsam penceresi açık) takım
 * dizini ve `/me` okunur — bir kez; başarısız olursa "okunamadı" + yeniden dene (çip "adı okunamayan takım" der, çıplak kimlik
 * asla). `/me` okunamazsa seçenekler kurum geneli dizinden değil, hiç verilmez (kapsamlı kullanıcıya görmediği takım sunulmaz).
 */
function useScopeTeams(enabled, monitoringAll) {
  const [st, setSt] = useState({ state: 'idle', directory: null, me: null })
  const [nonce, setNonce] = useState(0)
  useEffect(() => {
    if (!enabled) return undefined
    let alive = true
    setSt((s) => (s.state === 'ok' ? s : { ...s, state: 'loading' }))
    Promise.all([api.teams.directory(), monitoringAll === true ? Promise.resolve(null) : api.getMe()])
      .then(([dir, me]) => {
        if (!alive) return
        const directory = dir?.success !== false && Array.isArray(dir?.data) ? dir.data : null
        const meData = me == null ? null : (me?.success === false ? undefined : (me?.data ?? me))
        if (!directory || meData === undefined) { setSt((s) => ({ ...s, state: 'failed' })); return }
        setSt({ state: 'ok', directory, me: meData })
      })
      .catch(() => { if (alive) setSt((s) => ({ ...s, state: 'failed' })) })
    return () => { alive = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [enabled, nonce, monitoringAll])
  return useMemo(() => {
    const names = new Map((st.directory || []).map((x) => [Number(x.id), x.name]))
    const options = st.state === 'ok' ? scopeTeamOptions(st.directory, st.me, monitoringAll) : []
    return { state: st.state, names, options, retry: () => setNonce((n) => n + 1) }
  }, [st, monitoringAll])
}
