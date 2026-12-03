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

/**
 * Adres bu takımın istenen gün sayfası mı (yalnız ADRES; sayfanın yayımladığı konum yoksa yedek)? `day` null = bugün: sayfa
 * bugünü adreste `or_day` YAZMADAN gösterir, yani `or_day` olmayan adres bugündür. Varsayılan takım da adrese yazılmaz:
 * `or_team` yoksa takım bilinmez → false (gezinme yapılır, yanlış "zaten orada" denmez).
 */
export function isRoutineDaySearch(search, teamId, day = null) {
  try {
    const p = new URLSearchParams(search || '')
    if (p.get('tab') !== 'oncallroutines' || p.get('or_team') !== String(teamId)) return false
    const view = p.get('or_view')
    if (view && view !== 'today') return false
    const at = p.get('or_day')
    return (isRoutineDay(at) ? at : null) === (isRoutineDay(day) ? day : null)
  } catch {
    return false
  }
}

/**
 * NÖBET RUTİNLERİ SAYFASININ KONUMU (inceleme 2026-12-03): sayfa açıkken seçili takımı, görünümü ve günü buraya yayımlar.
 * Adres bunu söyleyemez (varsayılan takım ve bugün adrese yazılmaz). Değer PENCERE nesnesinde tutulur: App'in "günü aç"
 * kararı ve panelin süre-sonu yedeği (aynı kökenden açan pencereyi okur) AYNI değeri görür. Sayfa kapanınca silinir.
 */
const PAGE_KEY = '__smOnCallRoutinePage'

/** Sayfanın konumunu yayımlar (`teamId` yoksa siler); dönen işlev yalnız KENDİ yayımladığı değeri siler. */
export function publishRoutinePage(state, win = globalThis) {
  const value = state && state.teamId != null && String(state.teamId) !== ''
    ? Object.freeze({
      teamId: String(state.teamId),
      view: String(state.view || ''),
      day: isRoutineDay(state.day) ? String(state.day) : null,
      today: isRoutineDay(state.today) ? String(state.today) : null,
    })
    : null
  try { win[PAGE_KEY] = value } catch { /* yok */ }
  return () => {
    try { if (win[PAGE_KEY] === value) win[PAGE_KEY] = null } catch { /* yok */ }
  }
}

/** Pencerenin yayımlanmış sayfa konumu (yoksa null). */
export function routinePageOf(win = globalThis) {
  try {
    const v = win?.[PAGE_KEY]
    return v && typeof v === 'object' && typeof v.teamId === 'string' ? v : null
  } catch {
    return null
  }
}

/**
 * Pencere bu takımın istenen gününde mi (`day` null = bugün)? Sayfanın yayımladığı konum varsa O karar verir (adres
 * sekmesi de Nöbet rutinleri olmalı); yoksa adres (`isRoutineDaySearch`).
 */
export function isRoutineDayOpen(win, teamId, day = null) {
  let search = ''
  try { search = String(win?.location?.search || '') } catch { return false }
  const want = isRoutineDay(day) ? day : null
  const page = routinePageOf(win)
  if (page) {
    try { if (new URLSearchParams(search).get('tab') !== 'oncallroutines') return false } catch { return false }
    if (page.teamId !== String(teamId) || page.view !== 'today') return false
    if (want == null) return page.day == null || page.day === page.today
    return page.day === want || (page.day == null && page.today === want)
  }
  return isRoutineDaySearch(search, teamId, want)
}

/**
 * App'in "günü aç" kararı (saf): zaten o takımın o günündeyse yalnız öne gelinir (sayfa yeniden bağlanmaz, "meşgul"
 * denmez); değilse `busy()` (açık pencere / kaydedilmemiş iş) reddeder; yoksa gün açılır. Bugün adrese yazılmaz (gece
 * yarısından sonra eski güne çakılı kalmasın).
 */
export function routineOpenDecision(win, teamId, day, busy = () => false) {
  if (isRoutineDayOpen(win, teamId, day)) return { kind: 'front' }
  if (busy()) return { kind: 'blocked' }
  const want = isRoutineDay(day) ? day : null
  const page = routinePageOf(win)
  const pin = want && !(page && page.today === want) ? want : null
  return { kind: 'open', params: { or_team: String(teamId), or_view: 'today', ...(pin ? { or_day: pin } : {}) } }
}

/**
 * Panelden "Ana pencerede aç": kanal raporu panelinin yolunun aynısı (`requestOpenInOpener`) — açan pencere günü UYGULAMA
 * İÇİNDE açar; orada açık pencere / kaydedilmemiş iş varsa `blocked` döner (panel ne yapılacağını söyler).
 */
export function openRoutineInMainWindow(teamId, day, win = globalThis.window, { timeoutMs = OPEN_REPORT_TIMEOUT_MS } = {}) {
  const url = routineDayUrl(teamId, day, win?.location)
  return requestOpenInOpener({
    url, win, timeoutMs, ackType: OPEN_ROUTINE_ACK,
    alreadyThere: (opener) => isRoutineDayOpen(opener, teamId, isRoutineDay(day) ? day : null),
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
