import {
  OPEN_REPORT_TIMEOUT_MS, PANEL_FEATURES, listenOpenRequests, requestOpenInOpener,
} from '../techerror/capture/panelWindow.js'

/**
 * NÖBET RUTİNİ "GÖRSEL PANELİ" PENCERESİ (2026-12-03, kullanıcı isteği: "Teknik Hata Raporları görsele nasıl yaklaşıyorsa
 * nöbet rutinleri de benzer bir yaklaşım sergilesin"). Kanal raporunun Görsel panelinin (`techerror/capture/panelWindow.js`)
 * aynı açılış / "Ana pencerede aç" yolu: `?tab=oncallroutines&or_view=images&or_team=<takım>&or_day=<gün>` adresi App'in
 * kenar çubuksuz kabuğunda açılır (520 × 900), seçili günün AÇIK sorunlarının görsel alanlarını gösterir.
 *
 * <p>Bu modül App'in açılış paketindedir: YALNIZ bağımlılıksız `panelWindow.js`'i içe alır (lazyChunks kapısı). Panel
 * sayfasının kendisi (`RoutineImagesPanelPage.jsx`) tembel yüklenir.
 */

export const ROUTINE_VIEW_IMAGES = 'images'
const TEAM_RE = /^[1-9][0-9]{0,17}$/
const DAY_RE = /^(\d{4})-(\d{2})-(\d{2})$/

/** `yyyy-MM-dd` ve takvimde var olan bir gün mü (2026-02-31 değil)? */
export function isRoutineDay(s) {
  const m = DAY_RE.exec(String(s ?? ''))
  if (!m) return false
  const y = Number(m[1])
  const mo = Number(m[2])
  const d = Number(m[3])
  if (mo < 1 || mo > 12 || d < 1) return false
  const days = new Date(Date.UTC(y, mo, 0)).getUTCDate()
  return d <= days
}

/** Bu pencerenin bu oturumda paneli açtığı takımlar (pencereye dönünce ana pencere de yeniden okur). */
const opened = new Set()
export const routinePanelOpenedFor = (teamId) => opened.has(String(teamId))

/** Panel penceresinin adı: aynı takım için tek panel (ikinci tıklama aynı pencereyi öne getirir). */
export const routinePanelWindowName = (teamId) => `sm-or-images-${teamId}`

/** Panel adresi. `day` yoksa (ya da geçersizse) panel bugünü açar. */
export function routinePanelUrl(teamId, day, loc = globalThis.location) {
  const path = loc?.pathname || '/'
  const d = isRoutineDay(day) ? `&or_day=${encodeURIComponent(day)}` : ''
  return `${path}?tab=oncallroutines&or_view=${ROUTINE_VIEW_IMAGES}&or_team=${encodeURIComponent(teamId)}${d}`
}

/** Ana penceredeki gün sayfasının adresi (panelin "Ana pencerede aç"ı, yeni sekme / adres yedeği). */
export function routineDayUrl(teamId, day, loc = globalThis.location) {
  const path = loc?.pathname || '/'
  const d = isRoutineDay(day) ? `&or_day=${encodeURIComponent(day)}` : ''
  return `${path}?tab=oncallroutines&or_view=today&or_team=${encodeURIComponent(teamId)}${d}`
}

/** Adres bir Nöbet rutini görsel paneliyse `{ teamId, day }` (gün yoksa null), değilse null. */
export function routinePanelFromSearch(search = globalThis.location?.search || '') {
  try {
    const p = new URLSearchParams(search)
    if (p.get('tab') !== 'oncallroutines' || p.get('or_view') !== ROUTINE_VIEW_IMAGES) return null
    const team = p.get('or_team') || ''
    if (!TEAM_RE.test(team)) return null
    const day = p.get('or_day')
    return { teamId: team, day: isRoutineDay(day) ? day : null }
  } catch {
    return null
  }
}

/**
 * Paneli açar ya da öne getirir. Aynı takımın paneli zaten açıksa YENİDEN YÜKLENMEZ (başka güne bakılsa da): panel takımın
 * açık sorunlarını gösterir — gün yalnız başlıktaki tarih ve "Ana pencerede aç"ın hedefidir; yeniden yükleme paneldeki süren
 * yüklemeyi ve ekran paylaşımını keserdi. Başka takımın paneliyse o takıma geçirilir. `{ blocked: true, url }` = açılır
 * pencere engellendi.
 */
export function openRoutinePanel(teamId, day, win = globalThis.window) {
  const url = routinePanelUrl(teamId, day, win?.location)
  opened.add(String(teamId))
  let w = null
  try { w = win.open('', routinePanelWindowName(teamId), PANEL_FEATURES) } catch { w = null }
  if (!w) return { blocked: true, url }
  let needsNav = true
  try {
    const href = String(w.location?.href || '')
    const cur = href && href !== 'about:blank' ? routinePanelFromSearch(w.location.search) : null
    needsNav = !cur || cur.teamId !== String(teamId)
  } catch { needsNav = true }
  if (needsNav) {
    try { w.location.replace(url) } catch {
      try { w.location.href = url } catch { /* yok */ }
    }
  }
  try { w.focus() } catch { /* yok */ }
  return { blocked: false, url, win: w }
}

export const OPEN_ROUTINE_REQUEST = 'sm-or-open-day'
export const OPEN_ROUTINE_ACK = 'sm-or-open-day-ack'

/** Adres bu takımın gün sayfası mı (zaten oradaysa ana pencere yalnız öne gelir)? */
export function isRoutineDaySearch(search, teamId, day = null) {
  try {
    const p = new URLSearchParams(search || '')
    if (p.get('tab') !== 'oncallroutines' || p.get('or_team') !== String(teamId)) return false
    const view = p.get('or_view')
    if (view && view !== 'today') return false
    return !day || p.get('or_day') === day
  } catch {
    return false
  }
}

/**
 * Panelden "Ana pencerede aç": kanal raporu panelinin yolunun aynısı (`requestOpenInOpener`) — açan pencere günü UYGULAMA
 * İÇİNDE açar; orada açık pencere / kaydedilmemiş iş varsa `blocked` döner (panel ne yapılacağını söyler).
 */
export function openRoutineInMainWindow(teamId, day, win = globalThis.window, { timeoutMs = OPEN_REPORT_TIMEOUT_MS } = {}) {
  const url = routineDayUrl(teamId, day, win?.location)
  return requestOpenInOpener({
    url, win, timeoutMs, ackType: OPEN_ROUTINE_ACK,
    alreadyThere: (opener) => isRoutineDaySearch(opener.location.search, teamId, isRoutineDay(day) ? day : null),
    message: { type: OPEN_ROUTINE_REQUEST, teamId: String(teamId), day: isRoutineDay(day) ? day : null },
  })
}

/** Açan pencere tarafı: panelin "günü aç" isteğine abone olur (App bağlar). `handler({ teamId, day })`. */
export function onOpenRoutineRequest(handler, win = globalThis.window, { now = () => Date.now() } = {}) {
  return listenOpenRequests({
    type: OPEN_ROUTINE_REQUEST, ackType: OPEN_ROUTINE_ACK, win, now, handler,
    parse: (d) => {
      const teamId = String(d.teamId ?? '')
      if (!TEAM_RE.test(teamId)) return null
      return { teamId, day: isRoutineDay(d.day) ? String(d.day) : null }
    },
  })
}
