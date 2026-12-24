import { useSyncExternalStore } from 'react'
import { CAPTURE_IDLE_MS } from './captureModel.js'
import { attachVideo, readVideoFrame, releaseFrame, startLivePaint } from './frameReader.js'
import { onSessionReset } from '../../../utils/sessionResetBus.js'

/**
 * EKRAN PAYLAŞIMI OTURUMU — pencere başına TEK oturum (2026-10-18); 2026-12-24'ten beri oturum aynı anda en çok
 * {@link MAX_SHARES} paylaşım tutar (aşağıda "ÇOKLU PAYLAŞIM"). İlk "Ekrandan al" tarayıcının paylaşım seçicisini açar
 * (sekme / pencere / ekran); akış AÇIK kalır, sonraki her yuva yeniden seçmeden paylaşılan yüzeyin O ANKİ karesini alır
 * (kullanıcı Qlik sekmesine geçer, grafiği açar, döner, yuvanın "Ekrandan al"ına basar).
 *
 * <p>Akış (bütün izler) şu durumlarda durur: "Durdur", tarayıcının "Paylaşımı durdur"u (`ended`), rapordan / panelden
 * ayrılma (son kapsam bırakılınca), çıkış / oturum sıfırlama (`App.resetSessionData`), sayfa kapanışı ve
 * `CAPTURE_IDLE_MS` (10 dk) boyunca hiç kare alınmaması. Kareler tarayıcıdan ÇIKMAZ; yalnız kullanıcının onayladığı
 * bölge yüklenir.
 *
 * <p>Durum: `off` | `starting` (seçici açık) | `live`. `stopReason`: son durmanın nedeni (`user` | `ended` | `idle` |
 * `left` | `logout` | `pagehide`) — arayüz yalnız `ended` / `idle`'ı söyler.
 *
 * <p>CANLI ÖNİZLEME + KAYDIRMA (2026-11-19, kullanıcı isteği: "paylaşılan ekranda aşağı yukarı gidebilmeliyim, istediğim
 * noktayı seçip alabilmeliyim"): `paint(tuval)` paylaşılan yüzeyi kırpma penceresinin tuvaline canlı çizer; paylaşılan
 * yüzey bir tarayıcı SEKMESİYSE ve tarayıcı destekliyorsa (Captured Surface Control — Chrome / Edge 136+, masaüstü)
 * `forwardWheel(öğe)` o öğedeki fare tekerleğini paylaşılan sekmeye iletir (durumda `scroll: true`). Pencere / tüm ekran
 * paylaşımında tarayıcılar buna izin vermez (`scroll: false`). İlk kullanımda tarayıcı kullanıcıdan izin ister
 * (`captured-surface-control`); `scrollPermission()` izin durumunu söyler. İzin sorusu yalnız kullanıcının TIKLAMASIYLA
 * açtırılır: belgelere göre hareketsiz çağrı reddedilir (`scrollNeedsGesture`), Chromium 159 ise hareketsiz çağrıda soruyu
 * açıp yanıtı bekler (gerçek tarayıcı deneyi, 2026-11-19) — çağıran iki davranışa da dayanmaz, önce izin durumuna bakar.
 */

/** Sıradaki tekerlek çağrısı bir öncekini en çok bu kadar bekler (yanıtlanmayan izin sorusu sırayı sonsuza dek tutamaz). */
export const WHEEL_QUEUE_WAIT_MS = 10_000
/** İzin durumu sorgusu en çok bu kadar beklenir; yanıt gelmezse durum "bilinmiyor" sayılır. */
export const PERMISSION_QUERY_MS = 2000
/** Paylaşılan sekmeyi kaydırma izninin adı (Permissions API + Permissions-Policy). */
export const SCROLL_PERMISSION = 'captured-surface-control'

/**
 * getDisplayMedia seçenekleri: yalnız görüntü, yüksek çözünürlük (8K'ya kadar), düşük kare hızı (canlı önizlemede kaydırma
 * akıcı görünsün diye 10), yüzey değiştirme açık. `displaySurface: 'browser'` yalnız bir TERCİHTİR: seçici "sekme"
 * bölmesiyle açılır (açılan pencerede yalnız sekme paylaşımı buradan kaydırılabilir); kullanıcı pencere / ekran da seçebilir.
 */
export const DISPLAY_OPTIONS = Object.freeze({
  video: {
    width: { ideal: 3840, max: 7680 }, height: { ideal: 2160, max: 4320 }, frameRate: { ideal: 10, max: 10 },
    displaySurface: 'browser',
  },
  audio: false,
  surfaceSwitching: 'include',
  selfBrowserSurface: 'exclude',
  systemAudio: 'exclude',
})

export class CaptureError extends Error {
  /**
   * `kind`: denied (kullanıcı vazgeçti / izin yok — sessiz not) | failed | ended | busy | unsupported | limit (zaten
   * {@link MAX_SHARES} paylaşım açık — seçici açılmadı); kaydırma için
   * scrollUnsupported (sekme değil / tarayıcı desteklemiyor) | scrollNeedsGesture (izin yok — tıklama içinde çağrılmalı) |
   * scrollDenied (NotAllowedError: kullanıcı / izin politikası engelledi YA DA izin sorusu yanıtlanmadan kapatıldı —
   * hangisi olduğunu `scrollPermission()` söyler) | scrollFailed
   */
  constructor(kind, cause) {
    super(kind)
    this.name = 'CaptureError'
    this.kind = kind
    this.cause = cause
  }
}

/** Bu pencerede ekran paylaşımı var mı (güvenli bağlam + getDisplayMedia)? */
export function canCaptureScreen() {
  try {
    if (globalThis.isSecureContext === false) return false
    return typeof globalThis.navigator?.mediaDevices?.getDisplayMedia === 'function'
  } catch {
    return false
  }
}

/**
 * Aynı anda en çok bu kadar paylaşım (2026-12-24, kullanıcı isteği: "aynı anda 2-3 ekrandan görüntü paylaşımı yapılabilir
 * olsun. sekmeler arasında gezebileyim"). Fazlası seçici AÇILMADAN reddedilir (`limit`).
 */
export const MAX_SHARES = 3

const NO_SHARES = Object.freeze([])
const NO_STOP = Object.freeze({
  stopReason: null, stoppedAt: 0, stoppedLabel: '', stoppedSurface: '', stoppedOrdinal: 0, stoppedRemaining: 0, stoppedId: null,
})

/**
 * Oturum fabrikası (testler sahte bağımlılıkla kurar). `media()`: mediaDevices; `attach(stream)` → video;
 * `read(video, track)` → kare; `paintLive(video, tuval, seçenekler)` → durdurma fonksiyonu; `permissions()` → Permissions
 * API (izin durumu sorgusu); zamanlayıcılar enjekte edilebilir; `max` = aynı anda en çok paylaşım.
 *
 * <p>ÇOKLU PAYLAŞIM (2026-12-24): oturum en çok {@link MAX_SHARES} paylaşımın KAYDIDIR. Her paylaşımın kendi akışı, izi,
 * videosu, boşta sayacı, kaynak adı / yüzey türü, `CaptureController`'ı ve tekerlek sırası vardır; tarayıcının
 * "Paylaşımı durdur"u ve 10 dk boşta yalnız O paylaşımı kapatır. "Etkin" paylaşım "Ekrandan al"ın varsayılanıdır: yeni
 * açılan paylaşım etkin olur; etkin olan kapanınca en son açılan kalan paylaşım etkin olur. Çıkış, sayfa kapanışı ve son
 * kapsamın bırakılması HEPSİNİ kapatır.
 *
 * <p>Durum (`getState()`): üst düzey alanlar ETKİN paylaşımı yansıtır (`status` off | starting | live, `label`, `surface`,
 * `scroll`) — tek paylaşım kullanan çağıranlar için bugünkü sözleşme aynen; `shares` (yalnız canlı paylaşımlar, açılış
 * sırasıyla: `id`, `index` (1'den), `label`, `surface`, `scroll`, `active`, `ordinal`), `activeId`, `count`, `starting`
 * (seçici açık), `max`; son durma: `stopReason`, `stoppedAt`, `stoppedLabel`, `stoppedSurface`, `stoppedOrdinal`,
 * `stoppedRemaining` (durmadan sonra kalan canlı paylaşım), `stoppedId`.
 *
 * <p>NUMARALI AD (2026-12-24, inceleme): Chrome sekme paylaşımının iz etiketi makine kimliğidir (adı yoktur) — iki sekme
 * "paylaşılan sekme" diye ayırt edilemezdi. Her paylaşım canlı olduğu anda yüzey türüne göre KALICI bir sıra numarası alır
 * (`ordinal`: sekmeler 1, 2…; pencereler 1, 2…; ekranlar 1, 2…) — başka paylaşım kapansa da değişmez; arayüz adı yoksa
 * "Sekme 2" der. Sayaç yalnız hiç paylaşım kalmayınca sıfırlanır; yüzey türü değişirse (tarayıcıdan kaynak değiştirme) o
 * türün sıradaki numarasını alır.
 */
export function createCaptureSession({
  media = () => globalThis.navigator?.mediaDevices,
  attach = attachVideo,
  read = readVideoFrame,
  release = releaseFrame,
  paintLive = startLivePaint,
  permissions = () => globalThis.navigator?.permissions,
  idleMs = CAPTURE_IDLE_MS,
  setTimer = (fn, ms) => setTimeout(fn, ms),
  clearTimer = (h) => clearTimeout(h),
  now = () => Date.now(),
  makeController = () => (typeof globalThis.CaptureController === 'function' ? new globalThis.CaptureController() : null),
  max = MAX_SHARES,
} = {}) {
  const limit = Math.max(1, Math.floor(Number(max) || MAX_SHARES))
  // Paylaşımlar açılış sırasıyla (seçicisi açık olan dahil)
  let shares = []
  let activeId = null
  let nextId = 1
  // Yüzey türü → o türde verilen son sıra numarası (numaralı ad); hiç paylaşım kalmayınca sıfırlanır
  let ordinals = new Map()
  let lastStop = NO_STOP
  let scopes = 0
  let releaseTimer = null
  const listeners = new Set()
  let state = snapshot()

  function snapshot() {
    const live = shares.filter((x) => x.status === 'live')
    const act = live.find((x) => x.id === activeId) || null
    const pending = shares.some((x) => x.status === 'starting')
    const list = live.length
      ? Object.freeze(live.map((x, i) => Object.freeze({
        id: x.id, index: i + 1, label: x.label, surface: x.surface, scroll: x.scroll, active: x.id === activeId,
        ordinal: x.ordinal,
      })))
      : NO_SHARES
    return Object.freeze({
      status: act ? 'live' : pending ? 'starting' : 'off',
      label: act ? act.label : '',
      surface: act ? act.surface : '',
      scroll: !!act?.scroll,
      ...lastStop,
      shares: list,
      activeId: act ? act.id : null,
      count: live.length,
      starting: pending,
      max: limit,
    })
  }

  function publish() {
    state = snapshot()
    for (const fn of [...listeners]) {
      try { fn() } catch { /* dinleyici hatası diğerlerini durdurmaz */ }
    }
  }

  const liveShare = (id) => shares.find((x) => x.id === id && x.status === 'live') || null
  const activeShare = () => (activeId != null ? liveShare(activeId) : null)
  const liveCount = () => shares.filter((x) => x.status === 'live').length

  /** Numaralı ad için yüzey türü: sekme, pencere, ekran, bilinmeyen (paylaşım). */
  const kindOf = (surface) => (surface === 'browser' ? 'tab' : surface === 'window' ? 'window'
    : surface === 'monitor' ? 'screen' : 'share')

  /** Paylaşıma, yüzey türünde sıradaki numarayı verir (zaten o türde numarası varsa dokunmaz). */
  function assignOrdinal(sh) {
    const k = kindOf(sh.surface)
    if (sh.ordinal > 0 && sh.ordinalKind === k) return
    const n = (ordinals.get(k) || 0) + 1
    ordinals.set(k, n)
    sh.ordinal = n
    sh.ordinalKind = k
  }

  /** Hiç paylaşım kalmadıysa numaralar baştan başlar. */
  function resetOrdinalsIfEmpty() {
    if (!shares.length) ordinals = new Map()
  }

  function newShare() {
    return {
      id: nextId++, status: 'starting', label: '', surface: '', scroll: false, ordinal: 0, ordinalKind: '',
      stream: null, video: null, track: null,
      // Paylaşımın denetleyicisi (CaptureController): odak davranışı + paylaşılan sekmeyi kaydırma (forwardWheel)
      controller: null,
      // forwardWheel çağrıları SIRAYLA işlenir: "durdur" ile "yeni öğe" çağrıları yarışmasın (son çağrı kazanır)
      wheelQueue: Promise.resolve(),
      // Sırada bekleyen çağrıların süre sınırı zamanlayıcıları: paylaşım durunca hepsi iptal edilir (zamanlayıcı kalmaz)
      wheelWaits: new Set(),
      // Bu paylaşımda tarayıcıya bir ÖĞE için forwardWheel çağrısı yapıldı mı — yapılmadıysa "durdur" çağrısı da yapılmaz
      // (izin sorulmamışken, kullanıcı hiçbir şeye basmadan tarayıcının kaydırma arayüzüne dokunulmaz)
      wheelIssued: false,
      // Her forwardWheel isteğinde artar; `wheelWant` = en son istenen hedef (öğe ya da null). Yanıtı geç gelen bir öğe
      // çağrısı (yanıtlanmayan izin sorusu) arada "durdur" istendiyse iletimi hemen kapatır — iki sekme birden kaymaz
      wheelGen: 0,
      wheelWant: null,
      idleTimer: null,
      // Durduruldu: seçici açıkken durdurulduysa gelen akış hemen kapatılır; geç gelen olaylar yok sayılır
      dead: false,
    }
  }

  function stopTracks(s) {
    try { for (const tr of s?.getTracks?.() || []) tr.stop() } catch { /* yok */ }
  }

  function teardownShare(sh) {
    if (sh.idleTimer != null) { clearTimer(sh.idleTimer); sh.idleTimer = null }
    const s = sh.stream
    sh.stream = null
    sh.track = null
    sh.controller = null
    sh.wheelIssued = false
    sh.wheelQueue = Promise.resolve()
    // Sırada bekleyenler hemen serbest kalır: zamanlayıcı kalmaz; çalışınca paylaşım öldüğü için tarayıcıya çağrı yapmazlar
    for (const w of [...sh.wheelWaits]) w.release()
    stopTracks(s)
    if (sh.video) {
      try { sh.video.pause?.() } catch { /* yok */ }
      try { sh.video.srcObject = null } catch { /* yok */ }
      sh.video = null
    }
  }

  /** Tek paylaşımı kapatır (izleri, sayacı, tekerlek sırası); etkinse en son açılan kalan paylaşım etkin olur. */
  function stopShareObj(sh, reason) {
    if (!sh || sh.dead) return false
    sh.dead = true
    teardownShare(sh)
    shares = shares.filter((x) => x !== sh)
    resetOrdinalsIfEmpty()
    if (activeId === sh.id) {
      const next = [...shares].reverse().find((x) => x.status === 'live')
      activeId = next ? next.id : null
    }
    lastStop = Object.freeze({
      stopReason: reason, stoppedAt: now(), stoppedLabel: sh.label, stoppedSurface: sh.surface,
      stoppedOrdinal: sh.ordinal, stoppedRemaining: liveCount(), stoppedId: sh.id,
    })
    publish()
    return true
  }

  /** Bütün paylaşımları kapatır (Tümünü durdur, çıkış, ayrılma, sayfa kapanışı). Kapalıyken hiçbir şey yayınlamaz. */
  function stop(reason = 'user') {
    const list = shares
    if (!list.length) return
    for (const sh of list) { sh.dead = true; teardownShare(sh) }
    shares = []
    resetOrdinalsIfEmpty()
    activeId = null
    const one = list.length === 1 ? list[0] : null
    lastStop = Object.freeze({
      stopReason: reason, stoppedAt: now(), stoppedLabel: one ? one.label : '', stoppedSurface: one ? one.surface : '',
      stoppedOrdinal: one ? one.ordinal : 0, stoppedRemaining: 0, stoppedId: one ? one.id : null,
    })
    publish()
  }

  /** Tek paylaşımı kapatır (paylaşım çubuğundaki satırın "Durdur"u). Bilinmeyen kimlik: hiçbir şey yapmaz. */
  function stopShare(id, reason = 'user') {
    return stopShareObj(shares.find((x) => x.id === id) || null, reason)
  }

  function touch(sh) {
    if (sh.idleTimer != null) clearTimer(sh.idleTimer)
    sh.idleTimer = setTimer(() => {
      sh.idleTimer = null
      if (!sh.dead && sh.status === 'live') stopShareObj(sh, 'idle')
    }, idleMs)
  }

  /**
   * Yeni paylaşım: seçiciyi açar. Kullanıcı hareketi kaybolmasın diye getDisplayMedia bu fonksiyonda İLK beklenen
   * çağrıdır (tıklama olayının içinde çağrılmalı). Döner: canlı paylaşım (etkin olur).
   */
  async function startShare() {
    const md = media()
    if (typeof md?.getDisplayMedia !== 'function') throw new CaptureError('unsupported')
    const sh = newShare()
    shares = [...shares, sh]
    lastStop = NO_STOP
    publish()
    let ctrl = null
    try {
      ctrl = makeController()
      // Paylaşılan sekmeye odak GEÇMESİN: kullanıcı kırpma penceresini burada görür (Chrome 109+)
      ctrl?.setFocusBehavior?.('no-focus-change')
    } catch { ctrl = null }
    let s
    try {
      s = await md.getDisplayMedia(ctrl ? { ...DISPLAY_OPTIONS, controller: ctrl } : DISPLAY_OPTIONS)
    } catch (e) {
      if (!sh.dead) {
        sh.dead = true
        shares = shares.filter((x) => x !== sh)
        resetOrdinalsIfEmpty()
        publish()
      }
      const name = e?.name
      throw new CaptureError(name === 'NotAllowedError' || name === 'AbortError' ? 'denied' : 'failed', e)
    }
    if (sh.dead) {
      // Seçici açıkken durduruldu (çıkış, ayrılma, satırın Durdur'u): gelen akış hemen kapatılır
      stopTracks(s)
      throw new CaptureError('ended')
    }
    const t = s?.getVideoTracks?.()[0]
    if (!t) {
      stopTracks(s)
      sh.dead = true
      shares = shares.filter((x) => x !== sh)
      resetOrdinalsIfEmpty()
      publish()
      throw new CaptureError('failed')
    }
    sh.stream = s
    sh.track = t
    sh.controller = ctrl
    // Tarayıcının "Paylaşımı durdur"u yalnız BU paylaşımı kapatır
    t.addEventListener?.('ended', () => { stopShareObj(sh, 'ended') })
    // Tarayıcının "bunun yerine bu sekmeyi paylaş"ı (surfaceSwitching) kaynağı aynı izde değiştirir: satırın adı güncellenir
    t.addEventListener?.('configurationchange', () => { if (!sh.dead) refreshSource(sh) })
    try {
      sh.video = await attach(s)
    } catch (e) {
      stopShareObj(sh, 'failed')
      throw new CaptureError('failed', e)
    }
    if (sh.dead) throw new CaptureError('ended')
    Object.assign(sh, { status: 'live' }, sourceOf(sh))
    assignOrdinal(sh)
    activeId = sh.id
    publish()
    // 10 dk sayacı paylaşım açılır açılmaz kurulur: ilk kare okunamasa da akış sonsuza dek açık kalmaz (inceleme 2026-10-18)
    touch(sh)
    return sh
  }

  /**
   * Paylaşımın o anki kaynağı: etiket (pencere / sekme başlığı), yüzey türü ve `scroll` = paylaşılan yüzey buradan
   * kaydırılabilir mi (yalnız tarayıcı SEKMESİ + `CaptureController.forwardWheel` olan tarayıcı).
   */
  function sourceOf(sh) {
    let surface = ''
    try { surface = String(sh.track?.getSettings?.().displaySurface || '') } catch { /* yok */ }
    let label = ''
    try { label = String(sh.track?.label || '') } catch { /* yok */ }
    return { label, surface, scroll: surface === 'browser' && typeof sh.controller?.forwardWheel === 'function' }
  }

  /** Paylaşılan kaynak değiştiyse (yüzey değiştirme) satır yeni adı gösterir; değişmediyse yayın yok. */
  function refreshSource(sh) {
    if (sh.dead || sh.status !== 'live' || !sh.track) return
    const next = sourceOf(sh)
    if (next.label !== sh.label || next.surface !== sh.surface || next.scroll !== sh.scroll) {
      Object.assign(sh, next)
      assignOrdinal(sh)
      publish()
    }
  }

  /**
   * CANLI ÖNİZLEME: paylaşılan yüzeyin karelerini verilen tuvale çizer (kırpma penceresinin sahnesi). `shareId` verilmezse
   * etkin paylaşım. Döner: durdurma fonksiyonu; paylaşım açık değilse `null`. Çizim yalnız durdurulana dek sürer — pencere
   * kapanınca / dondurulunca çağıran durdurur; paylaşım biterse video kare vermez.
   */
  function paint(canvas, opts, shareId = null) {
    const sh = shareId != null ? liveShare(shareId) : activeShare()
    if (!sh || !sh.video || !canvas) return null
    try {
      const stopPaint = paintLive(sh.video, canvas, opts)
      return typeof stopPaint === 'function' ? stopPaint : null
    } catch {
      return null
    }
  }

  /**
   * Kaydırma izninin durumu: `granted` | `prompt` (henüz sorulmadı / soru kapatıldı) | `denied` | `unknown` (tarayıcı
   * sorgulatmıyor ya da {@link PERMISSION_QUERY_MS} içinde yanıt vermedi). Hiç reddetmez; bekleme sınırlıdır. İzin siteye
   * aittir (paylaşım başına değil): bütün paylaşımlar için aynı yanıt.
   */
  function scrollPermission() {
    return new Promise((resolve) => {
      let done = false
      let timer = null
      const finish = (value) => {
        if (done) return
        done = true
        if (timer != null) { clearTimer(timer); timer = null }
        resolve(value)
      }
      timer = setTimer(() => { timer = null; finish('unknown') }, PERMISSION_QUERY_MS)
      try {
        const perms = permissions()
        if (typeof perms?.query !== 'function') { finish('unknown'); return }
        Promise.resolve(perms.query({ name: SCROLL_PERMISSION })).then(
          (st) => finish(st?.state === 'granted' || st?.state === 'prompt' || st?.state === 'denied' ? st.state : 'unknown'),
          () => finish('unknown'),
        )
      } catch {
        finish('unknown')
      }
    })
  }

  /**
   * Önceki tekerlek çağrısının bitmesini EN ÇOK {@link WHEEL_QUEUE_WAIT_MS} bekler (hiç reddetmez). Paylaşım durursa
   * bekleme hemen biter ({@link teardownShare}) — zamanlayıcı geride kalmaz.
   */
  function afterPrevious(sh, prev) {
    return new Promise((resolve) => {
      const wait = { release: null }
      let timer = null
      wait.release = () => {
        if (!sh.wheelWaits.delete(wait)) return
        if (timer != null) { clearTimer(timer); timer = null }
        resolve()
      }
      sh.wheelWaits.add(wait)
      timer = setTimer(() => { timer = null; wait.release() }, WHEEL_QUEUE_WAIT_MS)
      prev.then(wait.release)
    })
  }

  /**
   * Paylaşılan SEKMEYİ kaydırma: `element` üzerindeki fare tekerleği / dokunmatik yüzey hareketi paylaşılan sekmeye
   * iletilir (`null` = iletimi durdur). `shareId` verilmezse etkin paylaşım; her paylaşımın kendi denetleyicisi ve SIRASI
   * vardır. Yalnız o paylaşımın `scroll` durumu açıkken. İzin verilmemişse tarayıcı kullanıcıya sorar ve söz yanıt gelene
   * dek bekler — bu yüzden izin `prompt` iken çağrı yalnız kullanıcının tıklamasıyla yapılır (çağıran önce
   * {@link scrollPermission}'a bakar). Çağrılar sıraya konur ("durdur" ile "yeni öğe" yarışmasın); sıradaki çağrı öncekini
   * en çok {@link WHEEL_QUEUE_WAIT_MS} bekler, sonra beklemeden yapılır (yanıtsız kalan izin sorusu durdurmayı tutamaz —
   * bağlı olmayan eski öğeye iletim zararsızdır: o öğe tekerlek olayı almaz). "Durdur" yalnız bu paylaşımda bir öğe için
   * çağrı yapıldıysa tarayıcıya gider (hiç açılmamış iletim için tarayıcı arayüzüne dokunulmaz); paylaşım bittiyse hiç
   * gitmez.
   */
  function forwardWheel(element, shareId = null) {
    const sh = shareId != null ? shares.find((x) => x.id === shareId) || null : activeShare()
    if (!sh) return element == null ? Promise.resolve() : Promise.reject(new CaptureError('ended'))
    const c = sh.controller
    const gen = ++sh.wheelGen
    sh.wheelWant = element ?? null
    // Bu öğe çağrısından SONRA "durdur" istendi mi (kaynak değişti, pencere kapandı)?
    const stopRequestedAfter = () => sh.wheelGen !== gen && sh.wheelWant == null
    const run = async () => {
      if (element == null) {
        if (sh.dead || !sh.wheelIssued) return
        sh.wheelIssued = false
        // Paylaşım bu arada bittiyse denetleyici geçersizdir; durdurma hatası söylenmez
        try { await c?.forwardWheel?.(null) } catch { /* yok */ }
        return
      }
      if (sh.dead || sh.status !== 'live') throw new CaptureError('ended')
      // Sırada beklerken "durdur" istendi: tarayıcıya hiç gidilmez (izin sorusu da açılmaz)
      if (stopRequestedAfter()) throw new CaptureError('ended')
      if (!sh.scroll || typeof c?.forwardWheel !== 'function') throw new CaptureError('scrollUnsupported')
      try {
        sh.wheelIssued = true
        await c.forwardWheel(element)
      } catch (e) {
        const name = e?.name
        throw new CaptureError(name === 'NotAllowedError' ? 'scrollDenied' : name === 'InvalidStateError' ? 'scrollNeedsGesture'
          : name === 'NotSupportedError' ? 'scrollUnsupported' : 'scrollFailed', e)
      }
      if (sh.dead || sh.status !== 'live') throw new CaptureError('ended')
      if (stopRequestedAfter()) {
        // Yanıtı geç geldi (izin sorusu uzun süre yanıtsız kaldı) ve arada "durdur" istendi: iletim HEMEN kapatılır —
        // aksi hâlde başka bir paylaşıma geçilmişken bu sekme de kaymaya devam ederdi
        sh.wheelIssued = false
        try { await c.forwardWheel(null) } catch { /* yok */ }
        throw new CaptureError('ended')
      }
      // İletim şimdi açık: araya giren (süre sınırıyla öne geçen) bir "durdur" bayrağı indirmiş olabilir
      sh.wheelIssued = true
      touch(sh)
    }
    const p = afterPrevious(sh, sh.wheelQueue).then(run)
    sh.wheelQueue = p.catch(() => {})
    return p
  }

  /** Kullanıcı canlı önizlemeyle uğraşıyor (kaydırma, seçim): o paylaşımın 10 dakikalık boşta sayacı yeniden başlar. */
  function keepAlive(shareId = null) {
    const sh = shareId != null ? liveShare(shareId) : activeShare()
    if (sh) touch(sh)
  }

  /**
   * Bir paylaşımın o anki karesi. `shareId` verilmezse etkin paylaşım; hiç canlı paylaşım yoksa önce paylaşım başlatır
   * (seçici açılır — tıklama olayında ÇAĞRILMALI); yalnız seçici açıksa `busy`. `shareId` verilir ve o paylaşım artık
   * yoksa `ended`. Döner: `{ frame, shareId, surface, label }`.
   */
  async function grabFrame(shareId = null) {
    let sh
    if (shareId != null) {
      sh = liveShare(shareId)
      if (!sh) throw new CaptureError('ended')
    } else {
      sh = activeShare()
      if (!sh) {
        if (shares.some((x) => x.status === 'starting')) throw new CaptureError('busy')
        sh = await startShare()
      }
    }
    let frame
    try {
      frame = await read(sh.video, sh.track)
    } catch (e) {
      if (sh.dead || sh.status !== 'live') throw new CaptureError('ended', e)
      throw new CaptureError('failed', e)
    }
    if (sh.dead || sh.status !== 'live') {
      // Paylaşım okunurken bitti: kare kullanılmayacak, bellekte kalmasın
      try { release(frame) } catch { /* yok */ }
      throw new CaptureError('ended')
    }
    touch(sh)
    // Kullanıcı tarayıcıdan paylaşılan sekmeyi değiştirmiş olabilir (olay her tarayıcıda yok): her karede ad yeniden okunur
    refreshSource(sh)
    return { frame, shareId: sh.id, surface: sh.surface, label: sh.label }
  }

  /** Etkin paylaşımın o anki karesi (tek paylaşımlı çağıranlar için; {@link grabFrame}). */
  async function grab() {
    return (await grabFrame()).frame
  }

  /**
   * "+ Ekran ekle": yeni bir paylaşım açar (seçici — tıklama olayında ÇAĞRILMALI); açılan paylaşım etkin olur. Zaten
   * {@link MAX_SHARES} paylaşım varsa seçici açılmadan `limit`; başka bir seçici açıksa `busy`. Döner: `{ shareId,
   * surface, label }`.
   */
  async function addShare() {
    if (shares.some((x) => x.status === 'starting')) throw new CaptureError('busy')
    if (shares.length >= limit) throw new CaptureError('limit')
    const sh = await startShare()
    return { shareId: sh.id, surface: sh.surface, label: sh.label }
  }

  /**
   * Canlı paylaşımın kendi akışı (küçük canlı önizleme için; yeni akış AÇILMAZ, aynı MediaStream bir video öğesine
   * bağlanır). Paylaşım yoksa `null`.
   */
  function streamOf(id) {
    return liveShare(id)?.stream || null
  }

  /** Bir canlı paylaşımı etkin yapar ("Kullan"). Değişiklik yoksa / paylaşım yoksa false. */
  function setActive(id) {
    if (!liveShare(id) || activeId === id) return false
    activeId = id
    publish()
    return true
  }

  /** Son durma notunu kaldırır (gösterildi). */
  function clearStopReason() {
    if (lastStop.stopReason) {
      lastStop = Object.freeze({ ...lastStop, stopReason: null })
      publish()
    }
  }

  /**
   * Kapsam: paylaşımı kullanan görünüm (rapordaki görsel bölümleri, görsel paneli) bağlıyken tutar; son kapsam
   * bırakılınca bütün paylaşımlar durur ("rapordan ayrılma"). Bırakma bir tur ertelenir: aynı karede yeniden bağlanan
   * görünüm (StrictMode, yeniden kurulum) paylaşımı kesmez.
   */
  function retain() {
    scopes++
    if (releaseTimer != null) { clearTimeout(releaseTimer); releaseTimer = null }
    let released = false
    return () => {
      if (released) return
      released = true
      scopes = Math.max(0, scopes - 1)
      if (scopes > 0) return
      if (releaseTimer != null) clearTimeout(releaseTimer)
      releaseTimer = setTimeout(() => {
        releaseTimer = null
        if (scopes === 0) stop('left')
      }, 0)
    }
  }

  return {
    getState: () => state,
    subscribe: (fn) => { listeners.add(fn); return () => listeners.delete(fn) },
    grab,
    grabFrame,
    addShare,
    setActive,
    stopShare,
    streamOf,
    paint,
    forwardWheel,
    scrollPermission,
    keepAlive,
    stop,
    clearStopReason,
    retain,
    /** Testler: kapsam sayısı. */
    scopeCount: () => scopes,
  }
}

/** Bu pencerenin oturumu. */
export const captureSession = createCaptureSession()

/** Çıkış / oturum sıfırlama: paylaşım varsa kapatılır (App.resetSessionData). */
export function stopCaptureSession(reason = 'logout') {
  captureSession.stop(reason)
}

/** Paylaşım durumu (React). */
export function useCaptureState(session = captureSession) {
  return useSyncExternalStore(session.subscribe, session.getState, session.getState)
}

// Çıkış / oturum düşmesi / kullanıcı değişimi (App.resetSessionData): paylaşım kapanır. App bu modülü içe aktarmaz —
// açılış paketi büyümez; modül yüklenmediyse kapatılacak paylaşım da yoktur
onSessionReset(() => captureSession.stop('logout'))

// Sayfa kapanırken akış açık kalmasın (sekme kapanınca tarayıcı da durdurur; panel penceresinde açıkça)
try {
  globalThis.addEventListener?.('pagehide', () => captureSession.stop('pagehide'))
} catch { /* yok */ }
