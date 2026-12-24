import { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react'
import { Building2, Check, Copy, Eye, Filter, LayoutGrid, Palette, Pencil, Plus, RadioTower, RefreshCw, RotateCcw, Smartphone, Tv, Users } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useUserPrefs } from '../../hooks/useUserPrefs.js'
import { useUrlQuerySync, readUrlParam } from '../../hooks/useUrlQuerySync.js'
import { useCoarsePointer } from '../../hooks/useCoarsePointer.js'
import { useIsMobile } from '../../hooks/use-mobile.js'
import { usePermissions } from '../../contexts/PermissionsProvider.jsx'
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
import {
  CHANNEL_REPORTS, MAX_WIDGETS, NOC_CONSOLE, NOC_PRESET, ONCALL_ROUTINES, STAT_PRESET, addWidget, addableTypes, catalogEntry, effectiveLayout, moveWidget, moveWidgetTo,
  presetLayout, removeWidget, resizeWidget, scopeCaps, scopeLost, setWidgetScope, setWidgetSettings, setWidgetStyle, toDoc, typeVisible, visibleWidgets,
  widgetScope,
} from './myDashModel.js'
import {
  DASH_RANGES, PHONE_IDS_MAX, RANGE_TYPES, REFRESH_SECS, dashSettings, docPersonalized, phoneHidden, phoneOrder, pollMsOf, settingsLost, widgetLabel,
} from './dashSettingsModel.js'
import { DashPollContext, DashRangeContext } from './dashContext.js'
import WidgetSettingsDialog from './WidgetSettingsDialog.jsx'
import { scopeChipsOf, scopeTeamOptions } from './scopeLabels.js'
import ScopeDialog from './ScopeDialog.jsx'
import { WIDGETS } from './widgets.jsx'
import MyDashTv from './MyDashTv.jsx'

/** Pano dönemi seçeneklerinin etiketleri (`auto` = her kutu kendi dönemi). */
const RANGE_LABEL = Object.freeze({ auto: 'mydash.dash.rangeAuto', '24h': 'mydash.dash.range24h', '7d': 'mydash.dash.range7d' })
/** Yenileme sıklığı seçeneklerinin etiketleri. */
const REFRESH_LABEL = Object.freeze({ 30: 'mydash.dash.refresh30', 60: 'mydash.dash.refresh60', 120: 'mydash.dash.refresh120', 300: 'mydash.dash.refresh300' })
/** Sunucunun düşürdüğü kişiselleştirme alanlarının adları (eski sürüm sunucu). */
const LOST_LABEL = Object.freeze({ title: 'mydash.lost.title', thresholds: 'mydash.lost.thresholds', range: 'mydash.lost.range',
  refresh: 'mydash.lost.refresh', phone: 'mydash.lost.phone', note: 'mydash.lost.note', links: 'mydash.lost.links' })

/**
 * Izgara YOĞUN yerleşimli (`grid-flow-row-dense`): orta kutunun sığmadığı satır sonundaki boşluğu sonraki küçük kutu
 * doldurur — karışık boyutlarda delik kalmaz. Klavye/ekran okuyucu sırası liste sırasıdır (taşı düğmeleri onu değiştirir).
 *
 * "Panom" — kişisel pano (2026-10-11, kullanıcı kararı "Yeni 'Panom' sekmesi"; mevcut Pano değişmedi). Kullanıcı
 * katalogdan kutu ekler, kaldırır, boyutlandırır (küçük / orta / geniş) ve sıralar (masaüstünde sürükle-bırak, her
 * yerde ← → düğmeleri). Yerleşim kullanıcı tercihi `dashboard` anahtarında, sunucuda (her cihazda aynı pano).
 * Kutular mevcut uçları kullanır ve kendi kapsam/izin kurallarını taşır; yetkisi olmayan kutu ne katalogda ne panoda
 * görünür. "TV modu" (URL `md_tv=1`) duvar ekranı katmanını açar.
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
  const sentRef = useRef(null)
  const isPhone = useIsMobile()
  const rangeLabelId = useId()
  const refreshId = useId()

  useUrlQuerySync({ md_tv: tv ? '1' : null }, { debounceMs: 0 })

  const list = useMemo(() => effectiveLayout(prefs.dashboard, canView), [prefs.dashboard, canView])
  // Pano ayarları (P-C): dönem (null = her kutu kendi dönemi), yenileme sıklığı, ayrı telefon düzeni (null = masaüstüyle aynı)
  const settings = useMemo(() => dashSettings(prefs.dashboard), [prefs.dashboard])
  const phoneIds = settings.phoneWidgets
  const phoneSeparate = Array.isArray(phoneIds)
  const pollMs = pollMsOf(settings.refreshSec)
  const anyScoped = useMemo(() => list.some((w) => widgetScope(w)), [list])
  const scopeTeams = useScopeTeams(anyScoped || !!scopeEdit, scope?.monitoring_all)
  // Eski sürüm sunucu kapsam alanını ya da kişiselleştirme alanlarını düşürdüyse (kayıttan dönen belgede yok) kullanıcıya BİR
  // kez söylenir; yeniden gönderilmez (döngü yok)
  useEffect(() => {
    const sent = sentRef.current
    // Kendi iyimser güncellememiz (aynı nesne) henüz sunucu yanıtı değil — bekle
    if (!sent || prefs.dashboard === sent.raw) return
    // İlk FARKLI belge sunucunun yanıtıdır: bir kez değerlendirilir, sonra bırakılır (sonraki sekmeler arası okumalar
    // kullanıcının başka sekmedeki bilinçli değişikliğini "sunucu düşürdü" diye bildirmesin)
    sentRef.current = null
    const scopeGone = !!sent.list && scopeLost(sent.list, prefs.dashboard)
    const lost = sent.doc ? settingsLost(sent.doc, prefs.dashboard) : []
    if (scopeGone) setScopeLostShown(true)
    if (lost.length) setLostKinds(lost)
  }, [prefs.dashboard])
  // Kayıt kalıcı retle düştü (4xx): gönderdiğimiz belge sunucuya hiç yazılmadı — sonraki okuma sunucunun eski belgesini
  // getirir; bu "eski sürüm alanları düşürdü" DEĞİLDİR, denetim bırakılır (yanlış bant çıkmasın)
  useEffect(() => { if (prefs.dashboardRejected) sentRef.current = null }, [prefs.dashboardRejected])
  const shown = useMemo(() => visibleWidgets(list, canView), [list, canView])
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

  // Yetkiler gelmeden düzenleme / kayıt yok (2026-10-12): varsayılan düzen yetkiye göre süzülür; boş snapshot'la
  // kaydedilirse yetkili kutular belgeden düşerdi.
  const canEdit = prefs.ready && permsLoaded
  const titleOf = (type) => t('mydash.w.' + type)
  // Kutunun gösterilen adı: özel ad (P-C) ya da varsayılan çevrilmiş ad
  const labelOf = (w) => widgetLabel(w, t)

  const apply = (next, message, nextSettings = settings) => {
    if (!canEdit) return
    const doc = toDoc(next, nextSettings)
    const sentList = next.some((w) => w.scope) ? next : null
    const sentDoc = docPersonalized(doc) ? doc : null
    sentRef.current = sentList || sentDoc ? { list: sentList, doc: sentDoc, raw: doc } : null
    setScopeLostShown(false)
    setLostKinds([])
    prefs.setDashboard(doc)
    if (message) setAnnounce(message)
  }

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
    if (!canEdit) return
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
    const ok = await showConfirm({ title: t('mydash.resetTitle'), message: t('mydash.resetMsg'),
      confirmText: t('mydash.reset'), cancelText: t('dlg.cancel'), variant: 'warning' })
    if (!ok) return
    // Sıfırlama kişiselleştirme göndermez: önceki kaydın "düşürüldü mü" denetimi ve bandı bırakılır
    sentRef.current = null
    setLostKinds([])
    setScopeLostShown(false)
    prefs.setDashboard(null)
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
    return sc ? { scope: sc, scopeChips: scopeChipsOf(sc, { t, teamNames: scopeTeams.names, teamsState: scopeTeams.state }) } : {}
  }

  // 7/24 komuta düzeni: tek tıkla hazır yerleşim (onaylı — mevcut düzen değişir; çizilemeyen kutular korunur)
  const applyPreset = async (preset = NOC_PRESET, keys = 'mydash.preset') => {
    if (!canEdit) return
    const ok = await showConfirm({ title: t(keys + '.confirmTitle'), message: t('mydash.preset.confirmMsg'),
      confirmText: t('mydash.preset.apply'), cancelText: t('dlg.cancel'), variant: 'warning' })
    if (!ok) return
    // Hazır düzen yerleşimi değiştirir: telefon da yeni düzeni izler (ayrı telefon listesi bırakılır)
    apply(presetLayout(preset, list, canView), t(keys + '.done'), { ...settings, phoneWidgets: null })
    setCatalogOpen(false)
  }

  const dndFor = (w) => {
    if (!edit || coarse) return null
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
  const loadingPrefs = prefs.status === 'loading' || (!permsLoaded && !permsFailed && shown.length === 0)
  const editHint = !permsLoaded ? t('mydash.editUnavailablePerms') : t('mydash.editUnavailable')
  // Yeniden dene geri bildirim verir (inceleme 4): istek sürerken düğme meşgul — yine başarısız olursa "hiçbir şey olmadı" gibi durmaz
  const retryPerms = () => {
    if (retryingPerms) return
    setRetryingPerms(true)
    Promise.resolve().then(() => refreshPerms()).catch(() => {}).finally(() => setRetryingPerms(false))
  }

  return (
    <DashRangeContext.Provider value={settings.range}>
    <DashPollContext.Provider value={pollMs}>
    <div className="tab-content active" data-slot="mydash-page" data-edit={edit ? 'on' : 'off'} data-layout={isPhone ? 'phone' : 'desktop'}>
      <PageHeader icon={LayoutGrid} title={t('mydash.title')} description={t('mydash.desc')}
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
            {edit && (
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
            <Button type="button" variant={edit ? 'default' : 'outline'} className="pointer-coarse:h-10" disabled={!canEdit}
              title={canEdit ? undefined : editHint} aria-pressed={edit}
              onClick={() => { setEdit((v) => !v); setAnnounce('') }} data-slot="mydash-edit">
              {edit ? <Check aria-hidden="true" /> : <Pencil aria-hidden="true" />} {edit ? t('mydash.done') : t('mydash.edit')}
            </Button>
            <Button type="button" className="pointer-coarse:h-10" onClick={() => { setEdit(false); setTv(true) }} disabled={!shown.length} data-slot="mydash-tv-open">
              <Tv aria-hidden="true" /> {t('mydash.tv.open')}
            </Button>
          </div>
        )} />

      <p className="sr-only" aria-live="polite" data-slot="mydash-announce">{announce}</p>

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

      {!loadingPrefs && shown.length > 0 && (
        // Pano ayarları (P-C): dönem — yalnız ucu aralık alan kutular izler, sayfa hangileri olduğunu söyler — ve yenileme sıklığı
        <div className="@container mb-3" data-slot="mydash-settings">
          <div className="flex min-w-0 flex-col gap-3 rounded-lg border border-border bg-card p-3 @3xl:flex-row @3xl:items-start @3xl:justify-between">
            <div className="flex min-w-0 flex-col gap-1.5">
              <span id={rangeLabelId} className="text-sm font-medium">{t('mydash.dash.range')}</span>
              <ToggleGroup type="single" variant="outline" size="sm" value={settings.range || 'auto'} onValueChange={setRange}
                disabled={!canEdit} aria-labelledby={rangeLabelId} className="flex-wrap" data-slot="mydash-range">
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
              <NativeSelect id={refreshId} value={String(settings.refreshSec)} disabled={!canEdit}
                onChange={(e) => setRefresh(Number(e.target.value))} data-slot="mydash-refresh-interval">
                {REFRESH_SECS.map((s) => <NativeSelectOption key={s} value={String(s)}>{t(REFRESH_LABEL[s])}</NativeSelectOption>)}
              </NativeSelect>
              <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.dash.refreshHint')}</p>
            </div>
          </div>
        </div>
      )}

      {edit && (
        <p className="mb-3 text-sm text-muted-foreground" data-slot="mydash-edit-hint">
          {coarse ? t('mydash.editHintTouch') : t('mydash.editHint')}
        </p>
      )}

      {edit && (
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
              <Button type="button" variant="outline" size="sm" className="mt-2 pointer-coarse:h-10" onClick={copyDesktop} disabled={!canEdit}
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
          actions={canEdit ? (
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
            actions={canEdit ? (
              <Button type="button" variant="outline" className="pointer-coarse:h-10" onClick={copyDesktop} data-slot="mydash-copy-desktop">
                <Copy aria-hidden="true" /> {t('mydash.layout.copyDesktop')}
              </Button>
            ) : null} />
        </div>
      ) : (
        // TV kipi açıkken altındaki ızgara çizilmez: her kutu iki kez yoklanmasın (2026-10-12)
        <div className="@container" data-slot="mydash-grid-wrap">
          <div className="grid grid-flow-row-dense grid-cols-1 gap-4 @2xl:grid-cols-2 @4xl:grid-cols-3 @7xl:grid-cols-4" data-slot="mydash-grid">
            {gridShown.map((w, i) => {
              const def = WIDGETS[w.type]
              if (!def) return null
              const C = def.Component
              const frame = {
                widget: w, edit, tv: false, phone: isPhone, canPrev: i > 0, canNext: i < gridShown.length - 1,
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

      {edit && isPhone && hiddenOnPhone.length > 0 && !tv && (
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
                    disabled={!canEdit} aria-label={t('mydash.layout.showPhoneAria', labelOf(w))} data-slot="mydash-phone-show">
                    <Eye aria-hidden="true" /> {t('mydash.layout.showPhone')}
                  </Button>
                </ItemActions>
              </Item>
            ))}
          </ItemGroup>
        </section>
      )}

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
                  <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" onClick={() => applyPreset()} disabled={!canEdit}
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
                    disabled={!canEdit} aria-label={`${t('mydash.preset.apply')}: ${t('mydash.statWall.title')}`} data-slot="mydash-preset-stat-apply">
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

      {tv && <MyDashTv widgets={shown} refreshKey={refreshKey} onExit={() => setTv(false)}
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
