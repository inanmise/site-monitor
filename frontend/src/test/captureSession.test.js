import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import {
  CaptureError, DISPLAY_OPTIONS, MAX_SHARES, PERMISSION_QUERY_MS, SCROLL_PERMISSION, WHEEL_QUEUE_WAIT_MS, canCaptureScreen, captureSession,
  createCaptureSession,
} from '../components/techerror/capture/captureSession.js'
import { emitSessionReset } from '../utils/sessionResetBus.js'

// Ekran paylaşımı oturumu (2026-10-18): pencere başına tek akış; ilk "Ekrandan al" seçiciyi açar, sonrakiler aynı akıştan
// o anki kareyi alır. Durur: Durdur, tarayıcının "paylaşımı durdur"u (ended), son kapsamın bırakılması (rapordan
// ayrılma), çıkış (oturum sıfırlama), 10 dk kullanılmama.

function fakeStream(label = 'Qlik Sense — Kanal Raporu') {
  const listeners = {}
  const track = {
    label, stopped: false, kind: 'video',
    stop: vi.fn(() => { track.stopped = true }),
    addEventListener: (ev, fn) => { (listeners[ev] ||= []).push(fn) },
    getSettings: () => ({ displaySurface: 'browser', width: 1600, height: 900 }),
    fire: (ev) => (listeners[ev] || []).forEach((fn) => fn()),
  }
  return { track, getTracks: () => [track], getVideoTracks: () => [track] }
}

function setup(over = {}) {
  const stream = fakeStream()
  const timers = []
  const md = { getDisplayMedia: vi.fn(async () => stream) }
  const frame = { width: 1600, height: 900, canvas: {}, uniform: false }
  const session = createCaptureSession({
    media: () => md,
    attach: vi.fn(async () => ({ pause: vi.fn(), srcObject: null })),
    read: vi.fn(async () => frame),
    idleMs: 1000,
    setTimer: (fn, ms) => { const h = { fn, ms, on: true }; timers.push(h); return h },
    clearTimer: (h) => { if (h) h.on = false },
    makeController: () => null,
    ...over,
  })
  const fireIdle = () => { for (const h of timers.filter((x) => x.on)) { h.on = false; h.fn() } }
  return { session, md, stream, frame, fireIdle, timers }
}

describe('ekran paylaşımı oturumu', () => {
  it('ilk grab seçiciyi açar (yalnız görüntü, yüksek çözünürlük, düşük kare hızı, yüzey değiştirme); sonraki grab seçmeden kare alır', async () => {
    const { session, md, frame } = setup()
    expect(session.getState().status).toBe('off')
    const f1 = await session.grab()
    expect(f1).toBe(frame)
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(1)
    const opts = md.getDisplayMedia.mock.calls[0][0]
    expect(opts.audio).toBe(false)
    expect(opts.surfaceSwitching).toBe('include')
    expect(opts.video.frameRate.max).toBeLessThanOrEqual(10)
    expect(opts.video.width.ideal).toBeGreaterThanOrEqual(3840)
    expect(DISPLAY_OPTIONS.audio).toBe(false)
    expect(session.getState()).toMatchObject({ status: 'live', label: 'Qlik Sense — Kanal Raporu', surface: 'browser' })
    await session.grab()
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(1)
  })

  it('getDisplayMedia ilk çağrı (kullanıcı hareketi kaybolmaz): grab çağrıldığı anda, beklemeden', () => {
    const { session, md } = setup()
    session.grab().catch(() => {})
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(1)
    expect(session.getState().status).toBe('starting')
  })

  it('"Durdur" tüm izleri kapatır; sonraki grab yeniden seçici açar', async () => {
    const { session, md, stream } = setup()
    await session.grab()
    session.stop('user')
    expect(stream.track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', stopReason: 'user' })
    await session.grab()
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(2)
  })

  it('tarayıcıdan "Paylaşımı durdur" (ended) → kapanır, neden ended', async () => {
    const { session, stream } = setup()
    await session.grab()
    stream.track.fire('ended')
    expect(session.getState()).toMatchObject({ status: 'off', stopReason: 'ended' })
    session.clearStopReason()
    expect(session.getState().stopReason).toBeNull()
  })

  it('10 dk (burada 1 sn) kare alınmazsa durur; her kare sayacı yeniden kurar', async () => {
    const { session, stream, fireIdle, timers } = setup()
    await session.grab()
    expect(timers.at(-1).ms).toBe(1000)
    await session.grab()
    // Önceki zamanlayıcı iptal edildi, yalnız sonuncusu açık
    expect(timers.filter((h) => h.on)).toHaveLength(1)
    fireIdle()
    expect(stream.track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', stopReason: 'idle' })
  })

  it('kullanıcı seçiciden vazgeçer (NotAllowedError) → denied, durum kapalı; başka hata → failed', async () => {
    const denied = Object.assign(new Error('x'), { name: 'NotAllowedError' })
    const a = setup({ media: () => ({ getDisplayMedia: vi.fn(async () => { throw denied }) }) })
    await expect(a.session.grab()).rejects.toMatchObject({ kind: 'denied' })
    expect(a.session.getState().status).toBe('off')
    const other = Object.assign(new Error('x'), { name: 'NotReadableError' })
    const b = setup({ media: () => ({ getDisplayMedia: vi.fn(async () => { throw other }) }) })
    await expect(b.session.grab()).rejects.toMatchObject({ kind: 'failed' })
    const c = setup({ media: () => ({}) })
    await expect(c.session.grab()).rejects.toBeInstanceOf(CaptureError)
  })

  it('seçici açıkken ikinci grab → busy; seçici açıkken durdurulursa gelen akış hemen kapatılır', async () => {
    let resolve
    const stream = fakeStream()
    const { session } = setup({ media: () => ({ getDisplayMedia: () => new Promise((r) => { resolve = r }) }) })
    const p = session.grab()
    await expect(session.grab()).rejects.toMatchObject({ kind: 'busy' })
    session.stop('logout')
    resolve(stream)
    await expect(p).rejects.toMatchObject({ kind: 'ended' })
    expect(stream.track.stop).toHaveBeenCalled()
    expect(session.getState().status).toBe('off')
  })

  it('kapsam: son kapsam bırakılınca (bir tur sonra) paylaşım durur; aynı turda yeniden bağlanan kapsam kesmez', async () => {
    const { session, stream } = setup()
    const r1 = session.retain()
    await session.grab()
    r1()
    const r2 = session.retain()   // StrictMode / yeniden kurulum
    await new Promise((r) => setTimeout(r, 5))
    expect(session.getState().status).toBe('live')
    r2()
    r2()   // ikinci bırakma yok sayılır
    expect(session.scopeCount()).toBe(0)
    await new Promise((r) => setTimeout(r, 5))
    expect(stream.track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', stopReason: 'left' })
  })

  it('kare okunamazsa: akış bittiyse ended, değilse failed (neden korunur)', async () => {
    const noFrame = Object.assign(new Error('noFrame'), { kind: 'noFrame' })
    const { session } = setup({ read: vi.fn(async () => { throw noFrame }) })
    const e = await session.grab().catch((x) => x)
    expect(e).toMatchObject({ kind: 'failed' })
    expect(e.cause.kind).toBe('noFrame')
  })

  it('ilk kare okunamasa da 10 dk sayacı kuruludur: paylaşım açık kalmaz (inceleme 2026-10-18)', async () => {
    const noFrame = Object.assign(new Error('noFrame'), { kind: 'noFrame' })
    const { session, stream, fireIdle, timers } = setup({ read: vi.fn(async () => { throw noFrame }) })
    await session.grab().catch(() => {})
    expect(session.getState().status).toBe('live')
    expect(timers.filter((h) => h.on)).toHaveLength(1)
    fireIdle()
    expect(stream.track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', stopReason: 'idle' })
  })

  it('yüzey değiştirme (tarayıcıdan "bunun yerine bunu paylaş"): çipin adı sonraki karede ve configurationchange olayında güncellenir', async () => {
    const { session, stream } = setup()
    await session.grab()
    expect(session.getState()).toMatchObject({ label: 'Qlik Sense — Kanal Raporu', surface: 'browser' })
    stream.track.label = 'Grafana — Kanal Panosu'
    await session.grab()
    expect(session.getState()).toMatchObject({ status: 'live', label: 'Grafana — Kanal Panosu' })
    stream.track.label = 'screen:0:0'
    stream.track.getSettings = () => ({ displaySurface: 'monitor' })
    const seen = vi.fn()
    const off = session.subscribe(seen)
    stream.track.fire('configurationchange')
    expect(session.getState()).toMatchObject({ label: 'screen:0:0', surface: 'monitor' })
    expect(seen).toHaveBeenCalledTimes(1)
    // Değişiklik yoksa yayın yok
    stream.track.fire('configurationchange')
    expect(seen).toHaveBeenCalledTimes(1)
    off()
  })
})

// CANLI ÖNİZLEME + KAYDIRMA (2026-11-19, kullanıcı isteği: "paylaşılan ekranda aşağı yukarı gidebilmeliyim, istediğim
// noktayı seçip alabilmeliyim"). Gerçek Chromium 159 deneyi: izin verilmişken forwardWheel hareketsiz de çalışır ve
// tekerlek paylaşılan sekmeyi kaydırır; izin sorulmamışken çağrı hata vermez, izin sorusu yanıtlanana dek BEKLER.
describe('canlı önizleme ve paylaşılan sekmeyi kaydırma', () => {
  const controllerOf = (forwardWheel = vi.fn(async () => {})) => ({ setFocusBehavior: vi.fn(), forwardWheel })
  const tick = () => new Promise((r) => setTimeout(r, 0))
  const idleTimers = (timers) => timers.filter((h) => h.on && h.ms === 1000)

  it('seçici sekme bölmesiyle açılır; scroll yalnız sekme + forwardWheel olan tarayıcıda açık (pencere / ekran / eski tarayıcı kapalı)', async () => {
    expect(DISPLAY_OPTIONS.video.displaySurface).toBe('browser')
    const ctrl = controllerOf()
    const a = setup({ makeController: () => ctrl })
    expect(a.session.getState().scroll).toBe(false)
    await a.session.grab()
    expect(a.md.getDisplayMedia.mock.calls[0][0].controller).toBe(ctrl)
    expect(a.md.getDisplayMedia.mock.calls[0][0].video.displaySurface).toBe('browser')
    expect(ctrl.setFocusBehavior).toHaveBeenCalledWith('no-focus-change')
    expect(a.session.getState()).toMatchObject({ status: 'live', surface: 'browser', scroll: true })
    // Tarayıcıdan "bunun yerine bu pencereyi paylaş": kaydırma kapanır (yalnız sekme kaydırılabilir)
    a.stream.track.getSettings = () => ({ displaySurface: 'window' })
    a.stream.track.fire('configurationchange')
    expect(a.session.getState()).toMatchObject({ surface: 'window', scroll: false })
    a.session.stop('user')
    expect(a.session.getState().scroll).toBe(false)
    // Denetleyici yok (CaptureController'sız tarayıcı)
    const b = setup()
    await b.session.grab()
    expect(b.session.getState()).toMatchObject({ surface: 'browser', scroll: false })
    // forwardWheel'i olmayan denetleyici (Chrome < 136)
    const c = setup({ makeController: () => ({ setFocusBehavior: vi.fn() }) })
    await c.session.grab()
    expect(c.session.getState().scroll).toBe(false)
  })

  it('paint: paylaşım açıkken videoyu tuvale çizdirir, durdurma fonksiyonunu döndürür; kapalıyken / hata olursa null', async () => {
    const stopPaint = vi.fn()
    const paintLive = vi.fn(() => stopPaint)
    const video = { pause: vi.fn(), srcObject: null }
    const { session } = setup({ paintLive, attach: vi.fn(async () => video) })
    const canvas = {}
    expect(session.paint(canvas)).toBeNull()
    expect(paintLive).not.toHaveBeenCalled()
    await session.grab()
    const opts = { onResize: vi.fn() }
    expect(session.paint(canvas, opts)).toBe(stopPaint)
    expect(paintLive).toHaveBeenCalledWith(video, canvas, opts)
    expect(session.paint(null)).toBeNull()
    paintLive.mockImplementationOnce(() => { throw new Error('x') })
    expect(session.paint(canvas)).toBeNull()
    paintLive.mockImplementationOnce(() => undefined)
    expect(session.paint(canvas)).toBeNull()
    session.stop('user')
    expect(session.paint(canvas)).toBeNull()
  })

  it('forwardWheel: öğeyi denetleyiciye verir ve boşta sayacını yeniler; null iletimi durdurur, hiç reddetmez', async () => {
    const fw = vi.fn(async () => {})
    const { session, timers } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    const before = idleTimers(timers)
    expect(before).toHaveLength(1)
    const el = { id: 'pad' }
    await session.forwardWheel(el)
    expect(fw).toHaveBeenCalledWith(el)
    expect(before[0].on).toBe(false)
    expect(idleTimers(timers)).toHaveLength(1)
    await expect(session.forwardWheel(null)).resolves.toBeUndefined()
    expect(fw).toHaveBeenLastCalledWith(null)
    // Durdurma hatası söylenmez (paylaşım bittiyse denetleyici zaten geçersizdir)
    await session.forwardWheel(el)
    fw.mockImplementationOnce(() => Promise.reject(Object.assign(new Error('x'), { name: 'InvalidStateError' })))
    await expect(session.forwardWheel(null)).resolves.toBeUndefined()
    expect(fw).toHaveBeenCalledTimes(4)
    session.stop('user')
    await expect(session.forwardWheel(null)).resolves.toBeUndefined()
    await expect(session.forwardWheel(el)).rejects.toMatchObject({ kind: 'ended' })
    expect(fw).toHaveBeenCalledTimes(4)
    // Sıra zamanlayıcısı açık kalmadı
    expect(timers.filter((h) => h.on && h.ms === WHEEL_QUEUE_WAIT_MS)).toHaveLength(0)
  })

  it('hiç öğe için çağrı yapılmadıysa "durdur" tarayıcıya GİTMEZ (izin sorulmamışken kaydırma arayüzüne dokunulmaz); yapıldıysa bir kez gider', async () => {
    const fw = vi.fn(async () => {})
    const { session } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    await session.forwardWheel(null)
    await session.forwardWheel(null)
    expect(fw).not.toHaveBeenCalled()
    await session.forwardWheel('pad')
    await session.forwardWheel(null)
    await session.forwardWheel(null)
    expect(fw.mock.calls).toEqual([['pad'], [null]])
    // Reddedilen (izin verilmeyen) çağrıdan sonra da durdurma gider: tarayıcıya dokunuldu, temiz bırakılır
    fw.mockImplementationOnce(() => Promise.reject(Object.assign(new Error('x'), { name: 'NotAllowedError' })))
    await session.forwardWheel('pad2').catch(() => {})
    await session.forwardWheel(null)
    expect(fw.mock.calls).toEqual([['pad'], [null], ['pad2'], [null]])
  })

  it('paylaşım durunca sırada bekleyen çağrılar hemen serbest kalır: zamanlayıcı kalmaz, ölü denetleyiciye çağrı yapılmaz', async () => {
    const calls = []
    const fw = vi.fn((el) => { calls.push(el); return el === 'pad1' ? new Promise(() => {}) : Promise.resolve() })
    const { session, timers } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    session.forwardWheel('pad1').catch(() => {})   // izin sorusu açık: hiç yanıtlanmayacak
    const stopped = session.forwardWheel(null)
    const next = session.forwardWheel('pad2')
    await tick()
    // "Durdur" ilk çağrıyı, "yeni öğe" de durdurmayı bekliyor: iki süre sınırı kurulu
    expect(timers.filter((h) => h.on && h.ms === WHEEL_QUEUE_WAIT_MS)).toHaveLength(2)
    session.stop('user')
    await expect(stopped).resolves.toBeUndefined()
    await expect(next).rejects.toMatchObject({ kind: 'ended' })
    expect(calls).toEqual(['pad1'])
    expect(timers.filter((h) => h.on)).toHaveLength(0)
  })

  it('forwardWheel hataları türe çevrilir (neden korunur): NotAllowedError, InvalidStateError, NotSupportedError, diğer', async () => {
    const fw = vi.fn()
    const { session } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    const table = [['NotAllowedError', 'scrollDenied'], ['InvalidStateError', 'scrollNeedsGesture'],
      ['NotSupportedError', 'scrollUnsupported'], ['AbortError', 'scrollFailed']]
    for (const [name, kind] of table) {
      const cause = Object.assign(new Error('x'), { name })
      fw.mockRejectedValueOnce(cause)
      const e = await session.forwardWheel({}).catch((x) => x)
      expect(e).toBeInstanceOf(CaptureError)
      expect(e).toMatchObject({ kind, cause })
    }
    // Çağrı sürerken paylaşım biterse sonuç "ended"dir (başarı sayılmaz)
    let finish
    fw.mockImplementationOnce(() => new Promise((r) => { finish = r }))
    const p = session.forwardWheel({})
    await tick()
    session.stop('ended')
    finish()
    await expect(p).rejects.toMatchObject({ kind: 'ended' })
  })

  it('pencere / ekran paylaşımında forwardWheel scrollUnsupported; denetleyici hiç çağrılmaz', async () => {
    const fw = vi.fn(async () => {})
    const { session, stream } = setup({ makeController: () => controllerOf(fw) })
    stream.track.getSettings = () => ({ displaySurface: 'monitor' })
    await session.grab()
    expect(session.getState().scroll).toBe(false)
    await expect(session.forwardWheel({})).rejects.toMatchObject({ kind: 'scrollUnsupported' })
    expect(fw).not.toHaveBeenCalled()
  })

  it('çağrılar sırayla işlenir; yanıtsız kalan çağrı (açık izin sorusu) sıradakini en çok 10 sn tutar; geç gelen yanıt iletimi hemen kapatır', async () => {
    let allow
    const calls = []
    const fw = vi.fn((el) => { calls.push(el); return el === 'pad1' ? new Promise((r) => { allow = r }) : Promise.resolve() })
    const { session, timers } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    const p1 = session.forwardWheel('pad1')
    await tick()   // çağrı tarayıcıya gitti, izin sorusu açık
    const stopped = session.forwardWheel(null)
    await tick()
    // İzin sorusu yanıt bekliyor: durdurma sırada, denetleyiciye gitmedi
    expect(calls).toEqual(['pad1'])
    const waiting = timers.filter((h) => h.on && h.ms === WHEEL_QUEUE_WAIT_MS)
    expect(waiting).toHaveLength(1)
    // 10 sn doldu: durdurma beklemeden yapılır
    waiting[0].on = false
    waiting[0].fn()
    await stopped
    expect(calls).toEqual(['pad1', null])
    // Kullanıcı sonunda izin verdi (inceleme 2026-12-24): arada "durdur" istendiği için geç açılan iletim HEMEN kapatılır
    // (başka paylaşıma geçilmişken bu sekme kaymaya devam etmesin); çağrı başarı sayılmaz
    allow()
    await expect(p1).rejects.toMatchObject({ kind: 'ended' })
    expect(calls).toEqual(['pad1', null, null])
    await session.forwardWheel('pad2')
    expect(calls).toEqual(['pad1', null, null, 'pad2'])
    expect(timers.filter((h) => h.on && h.ms === WHEEL_QUEUE_WAIT_MS)).toHaveLength(0)
  })

  it('sırada beklerken "durdur" istenen öğe çağrısı tarayıcıya hiç gitmez (izin sorusu açılmaz)', async () => {
    let allow
    const calls = []
    const fw = vi.fn((el) => { calls.push(el); return el === 'pad0' ? new Promise((r) => { allow = r }) : Promise.resolve() })
    const { session } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    const p0 = session.forwardWheel('pad0')
    await tick()   // pad0 tarayıcıya gitti, izin sorusu açık
    const p1 = session.forwardWheel('pad1')
    const stopped = session.forwardWheel(null)
    await tick()
    expect(calls).toEqual(['pad0'])
    allow()
    // pad0'ın geç yanıtı kapatılır; pad1 hiç çağrılmaz; son "durdur" tarayıcıya ikinci kez gitmez (iletim zaten kapalı)
    await expect(p0).rejects.toMatchObject({ kind: 'ended' })
    await expect(p1).rejects.toMatchObject({ kind: 'ended' })
    await expect(stopped).resolves.toBeUndefined()
    expect(calls).toEqual(['pad0', null])
  })

  it('sıra: önceki çağrı bitince sıradaki çalışır (durdur → yeni öğe yarışmaz)', async () => {
    const order = []
    let release
    const fw = vi.fn((el) => {
      order.push(`başla:${el}`)
      if (el !== 'a') { order.push(`bitti:${el}`); return Promise.resolve() }
      return new Promise((r) => { release = () => { order.push('bitti:a'); r() } })
    })
    const { session } = setup({ makeController: () => controllerOf(fw) })
    await session.grab()
    const pa = session.forwardWheel('a')
    const pn = session.forwardWheel(null)
    const pb = session.forwardWheel('b')
    await tick()
    expect(order).toEqual(['başla:a'])
    release()
    await Promise.all([pa, pn, pb])
    expect(order).toEqual(['başla:a', 'bitti:a', 'başla:null', 'bitti:null', 'başla:b', 'bitti:b'])
  })

  it('scrollPermission: granted / prompt / denied; sorgu yoksa, hata verirse ya da 2 sn yanıt gelmezse unknown — hiç reddetmez', async () => {
    const query = vi.fn(async () => ({ state: 'prompt' }))
    const a = setup({ permissions: () => ({ query }) })
    await expect(a.session.scrollPermission()).resolves.toBe('prompt')
    expect(query).toHaveBeenCalledWith({ name: SCROLL_PERMISSION })
    expect(SCROLL_PERMISSION).toBe('captured-surface-control')
    query.mockResolvedValueOnce({ state: 'granted' })
    await expect(a.session.scrollPermission()).resolves.toBe('granted')
    query.mockResolvedValueOnce({ state: 'denied' })
    await expect(a.session.scrollPermission()).resolves.toBe('denied')
    query.mockResolvedValueOnce({ state: 'başka' })
    await expect(a.session.scrollPermission()).resolves.toBe('unknown')
    // Tarayıcı bu izin adını tanımıyor (TypeError)
    query.mockRejectedValueOnce(new TypeError('name'))
    await expect(a.session.scrollPermission()).resolves.toBe('unknown')
    query.mockImplementationOnce(() => { throw new TypeError('x') })
    await expect(a.session.scrollPermission()).resolves.toBe('unknown')
    expect(a.timers.filter((h) => h.on)).toHaveLength(0)
    const b = setup({ permissions: () => undefined })
    await expect(b.session.scrollPermission()).resolves.toBe('unknown')
    // Sorgu hiç yanıt vermez: süre dolunca bilinmiyor
    const c = setup({ permissions: () => ({ query: () => new Promise(() => {}) }) })
    const p = c.session.scrollPermission()
    const limit = c.timers.filter((h) => h.on && h.ms === PERMISSION_QUERY_MS)
    expect(limit).toHaveLength(1)
    limit[0].on = false
    limit[0].fn()
    await expect(p).resolves.toBe('unknown')
  })

  it('keepAlive: paylaşım açıkken boşta sayacını yeniler; kapalıyken sayaç kurmaz', async () => {
    const { session, stream, timers, fireIdle } = setup()
    session.keepAlive()
    expect(timers).toHaveLength(0)
    await session.grab()
    const first = idleTimers(timers)
    session.keepAlive()
    expect(first[0].on).toBe(false)
    expect(idleTimers(timers)).toHaveLength(1)
    fireIdle()
    expect(stream.track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', stopReason: 'idle', scroll: false })
  })
})

describe('pencerenin oturumu', () => {
  const md = { getDisplayMedia: vi.fn() }
  beforeEach(() => {
    Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: md })
  })
  afterEach(() => {
    captureSession.stop('test')
    delete navigator.mediaDevices
  })

  it('canCaptureScreen: getDisplayMedia varsa ve bağlam güvenliyse; yoksa false', () => {
    expect(canCaptureScreen()).toBe(true)
    Object.defineProperty(window, 'isSecureContext', { configurable: true, value: false })
    expect(canCaptureScreen()).toBe(false)
    delete window.isSecureContext
    delete navigator.mediaDevices
    expect(canCaptureScreen()).toBe(false)
  })

  it('oturum sıfırlama (çıkış / kullanıcı değişimi) açık paylaşımı kapatır', async () => {
    const s = fakeStream()
    md.getDisplayMedia.mockResolvedValue(s)
    // jsdom: video oynatma yok — attach/read gerçek, ama durum "starting" geçişi yeter: oturum kapanınca gelen akış kapanır
    const p = captureSession.grab().catch((e) => e)
    expect(captureSession.getState().status).toBe('starting')
    emitSessionReset()
    const e = await p
    expect(e).toMatchObject({ kind: 'ended' })
    expect(s.track.stop).toHaveBeenCalled()
    expect(captureSession.getState().status).toBe('off')
  })
})

// ÇOKLU PAYLAŞIM (2026-12-24, kullanıcı isteği: "aynı anda 2-3 ekrandan görüntü paylaşımı yapılabilir olsun. sekmeler
// arasında gezebileyim"): oturum en çok MAX_SHARES (3) paylaşım tutar; her paylaşımın kendi izi, boşta sayacı, adı ve
// tekerlek sırası vardır; "etkin" paylaşım "Ekrandan al"ın varsayılanıdır.
describe('çoklu paylaşım', () => {
  const tick = () => new Promise((r) => setTimeout(r, 0))
  function multi(over = {}) {
    const streams = [fakeStream('Qlik Sense — A'), fakeStream('Grafana — B'), fakeStream('Jira — C'), fakeStream('Dördüncü — D')]
    streams[1].track.getSettings = () => ({ displaySurface: 'window' })
    streams[2].track.getSettings = () => ({ displaySurface: 'monitor' })
    let n = 0
    const md = { getDisplayMedia: vi.fn(async () => streams[n++]) }
    const timers = []
    const read = vi.fn(async (video) => ({ from: video.stream.track.label }))
    const session = createCaptureSession({
      media: () => md,
      attach: vi.fn(async (s) => ({ pause: vi.fn(), srcObject: s, stream: s })),
      read,
      idleMs: 1000,
      setTimer: (fn, ms) => { const h = { fn, ms, on: true }; timers.push(h); return h },
      clearTimer: (h) => { if (h) h.on = false },
      makeController: () => null,
      ...over,
    })
    return { session, md, streams, read, timers }
  }

  it('MAX_SHARES 3; üç paylaşım aynı anda açılır, dördüncüsü seçici AÇILMADAN limit', async () => {
    const { session, md, streams } = multi()
    expect(MAX_SHARES).toBe(3)
    await session.grab()
    await session.addShare()
    await session.addShare()
    expect(session.getState()).toMatchObject({ status: 'live', count: 3, max: 3, starting: false })
    expect(session.getState().shares.map((s) => [s.index, s.label, s.surface])).toEqual([
      [1, 'Qlik Sense — A', 'browser'], [2, 'Grafana — B', 'window'], [3, 'Jira — C', 'monitor'],
    ])
    await expect(session.addShare()).rejects.toMatchObject({ kind: 'limit' })
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(3)
    expect(streams[3].track.stop).not.toHaveBeenCalled()
  })

  it('yeni paylaşım etkin olur; grab etkin paylaşımdan alır; setActive değiştirir; grabFrame(kimlik) o paylaşımdan', async () => {
    const { session } = multi()
    await session.grab()
    const b = await session.addShare()
    expect(b).toMatchObject({ label: 'Grafana — B', surface: 'window' })
    expect(session.getState()).toMatchObject({ activeId: b.shareId, label: 'Grafana — B', surface: 'window' })
    expect(await session.grab()).toEqual({ from: 'Grafana — B' })
    const a = session.getState().shares[0]
    expect(session.setActive(a.id)).toBe(true)
    expect(session.setActive(a.id)).toBe(false)
    expect(session.getState()).toMatchObject({ activeId: a.id, label: 'Qlik Sense — A', surface: 'browser' })
    expect(session.getState().shares.map((s) => s.active)).toEqual([true, false])
    expect(await session.grab()).toEqual({ from: 'Qlik Sense — A' })
    const r = await session.grabFrame(b.shareId)
    expect(r).toMatchObject({ frame: { from: 'Grafana — B' }, shareId: b.shareId, surface: 'window', label: 'Grafana — B' })
    // grabFrame(kimlik) etkin paylaşımı değiştirmez
    expect(session.getState().activeId).toBe(a.id)
    expect(session.setActive(999)).toBe(false)
  })

  it('satırın Durdur\'u yalnız o paylaşımı kapatır; etkin kapanınca en son açılan kalan etkin olur', async () => {
    const { session, streams } = multi()
    await session.grab()
    await session.addShare()
    const c = await session.addShare()
    const [a, b] = session.getState().shares
    expect(session.stopShare(c.shareId, 'user')).toBe(true)
    expect(streams[2].track.stop).toHaveBeenCalled()
    expect(streams[0].track.stop).not.toHaveBeenCalled()
    expect(streams[1].track.stop).not.toHaveBeenCalled()
    expect(session.getState()).toMatchObject({
      status: 'live', count: 2, activeId: b.id, stopReason: 'user', stoppedLabel: 'Jira — C', stoppedRemaining: 2, stoppedId: c.shareId,
    })
    // Kalan sıra numaraları yeniden 1'den
    expect(session.getState().shares.map((s) => [s.id, s.index])).toEqual([[a.id, 1], [b.id, 2]])
    expect(session.stopShare(c.shareId)).toBe(false)
    await expect(session.grabFrame(c.shareId)).rejects.toMatchObject({ kind: 'ended' })
  })

  it('tarayıcının "Paylaşımı durdur"u yalnız O paylaşımı kapatır; ad ve kalan sayı durma notunda', async () => {
    const { session, streams } = multi()
    await session.grab()
    await session.addShare()
    streams[1].track.fire('ended')
    expect(session.getState()).toMatchObject({
      status: 'live', count: 1, label: 'Qlik Sense — A', stopReason: 'ended', stoppedLabel: 'Grafana — B', stoppedSurface: 'window',
      stoppedRemaining: 1,
    })
    expect(streams[0].track.stop).not.toHaveBeenCalled()
    // Son paylaşım da biterse kapalı; kalan 0
    streams[0].track.fire('ended')
    expect(session.getState()).toMatchObject({ status: 'off', count: 0, stopReason: 'ended', stoppedRemaining: 0 })
  })

  it('her paylaşımın 10 dk sayacı ayrı: birinin karesi ötekini uzatmaz, sayaç dolan yalnız kendisi kapanır', async () => {
    const { session, streams, timers } = multi()
    await session.grab()
    const b = await session.addShare()
    const on = () => timers.filter((h) => h.on)
    expect(on()).toHaveLength(2)
    // B'nin karesi yalnız B'nin sayacını yeniler
    await session.grabFrame(b.shareId)
    expect(on()).toHaveLength(2)
    const aTimer = on()[0]
    aTimer.on = false
    aTimer.fn()
    expect(streams[0].track.stop).toHaveBeenCalled()
    expect(streams[1].track.stop).not.toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ count: 1, activeId: b.shareId, stopReason: 'idle', stoppedLabel: 'Qlik Sense — A', stoppedRemaining: 1 })
    // keepAlive(kimlik) o paylaşımın sayacını yeniler; kapalı paylaşım için hiçbir şey kurmaz
    const before = timers.length
    session.keepAlive(b.shareId)
    expect(timers.length).toBe(before + 1)
    session.keepAlive(12345)
    expect(timers.length).toBe(before + 1)
  })

  it('"Tümünü durdur", çıkış ve son kapsam HEPSİNİ kapatır; zamanlayıcı kalmaz', async () => {
    const { session, streams, timers } = multi()
    await session.grab()
    await session.addShare()
    session.stop('user')
    expect(streams[0].track.stop).toHaveBeenCalled()
    expect(streams[1].track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', count: 0, shares: [], stopReason: 'user', stoppedId: null, stoppedRemaining: 0 })
    expect(timers.filter((h) => h.on)).toHaveLength(0)
    vi.useFakeTimers()
    try {
      const m = multi()
      const release = m.session.retain()
      await m.session.grab()
      await m.session.addShare()
      release()
      vi.runAllTimers()
      expect(m.session.getState()).toMatchObject({ status: 'off', stopReason: 'left' })
      expect(m.streams[0].track.stop).toHaveBeenCalled()
      expect(m.streams[1].track.stop).toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  })

  it('ek paylaşımın seçicisi açıkken: grab etkin paylaşımdan alır, ikinci addShare busy; çıkışta gelen akış hemen kapanır', async () => {
    let resolve
    const first = fakeStream('Qlik Sense — A')
    const second = fakeStream('Grafana — B')
    let n = 0
    const md = { getDisplayMedia: vi.fn(() => (n++ === 0 ? Promise.resolve(first) : new Promise((r) => { resolve = r }))) }
    const { session } = multi({ media: () => md })
    await session.grab()
    const p = session.addShare()
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(2)
    expect(session.getState()).toMatchObject({ status: 'live', starting: true, count: 1 })
    await expect(session.addShare()).rejects.toMatchObject({ kind: 'busy' })
    expect(await session.grab()).toEqual({ from: 'Qlik Sense — A' })
    session.stop('logout')
    resolve(second)
    await expect(p).rejects.toMatchObject({ kind: 'ended' })
    expect(second.track.stop).toHaveBeenCalled()
    expect(first.track.stop).toHaveBeenCalled()
    expect(session.getState()).toMatchObject({ status: 'off', starting: false })
  })

  it('ek paylaşımın seçicisinde vazgeçmek açık paylaşımı etkilemez', async () => {
    const denied = Object.assign(new Error('x'), { name: 'NotAllowedError' })
    const first = fakeStream('Qlik Sense — A')
    let n = 0
    const md = { getDisplayMedia: vi.fn(async () => { if (n++ === 0) return first; throw denied }) }
    const { session } = multi({ media: () => md })
    await session.grab()
    await expect(session.addShare()).rejects.toMatchObject({ kind: 'denied' })
    expect(session.getState()).toMatchObject({ status: 'live', count: 1, starting: false, label: 'Qlik Sense — A' })
    expect(first.track.stop).not.toHaveBeenCalled()
  })

  it('paint ve forwardWheel kimlik verilince o paylaşımın videosu / sırası', async () => {
    const paintLive = vi.fn(() => () => {})
    const { session } = multi({ paintLive })
    await session.grab()
    const b = await session.addShare()
    const a = session.getState().shares[0]
    session.paint({}, {}, a.id)
    expect(paintLive.mock.calls[0][0].stream.track.label).toBe('Qlik Sense — A')
    session.paint({}, {})
    expect(paintLive.mock.calls[1][0].stream.track.label).toBe('Grafana — B')
    expect(session.paint({}, {}, 4242)).toBeNull()
    // Denetleyicisi olmayan (makeController null) pencere paylaşımında tekerlek desteklenmez; kapanmış paylaşımda ended
    await expect(session.forwardWheel({}, b.shareId)).rejects.toMatchObject({ kind: 'scrollUnsupported' })
    await expect(session.forwardWheel({}, 4242)).rejects.toMatchObject({ kind: 'ended' })
    await expect(session.forwardWheel(null, 4242)).resolves.toBeUndefined()
  })

  it('tek paylaşımda üst düzey alanlar eskisi gibi; kapalıyken liste boş', async () => {
    const { session } = setup()
    expect(session.getState()).toMatchObject({ status: 'off', shares: [], count: 0, activeId: null, starting: false, max: 3 })
    await session.grab()
    const st = session.getState()
    expect(st).toMatchObject({ status: 'live', label: 'Qlik Sense — Kanal Raporu', surface: 'browser', count: 1 })
    expect(st.shares).toEqual([{ id: st.activeId, index: 1, label: 'Qlik Sense — Kanal Raporu', surface: 'browser', scroll: false, active: true, ordinal: 1 }])
  })

  // NUMARALI AD (inceleme 2026-12-24): Chrome sekme paylaşımında iz etiketi makine kimliğidir (ad boş kalır) — iki sekme
  // ayırt edilemiyordu. Her paylaşım yüzey türünde başlama sırasına göre KALICI bir numara alır.
  it('numara yüzey türüne göre başlama sırasıyla; kapanan paylaşımın numarası yeniden verilmez; hepsi kapanınca baştan', async () => {
    const streams = [fakeStream('web-contents-media-stream://1:2'), fakeStream(''), fakeStream('ekran:0'), fakeStream(''), fakeStream('')]
    streams[2].track.getSettings = () => ({ displaySurface: 'window' })
    let n = 0
    const md = { getDisplayMedia: vi.fn(async () => streams[n++]) }
    const { session } = multi({ media: () => md })
    await session.grab()
    await session.addShare()
    await session.addShare()
    expect(session.getState().shares.map((s) => [s.surface, s.ordinal])).toEqual([['browser', 1], ['browser', 2], ['window', 1]])
    const second = session.getState().shares[1]
    session.stopShare(second.id, 'user')
    expect(session.getState()).toMatchObject({ stoppedOrdinal: 2, stoppedSurface: 'browser' })
    // Birinci sekme numarasını korur; yeni sekme 3 olur (2 başka bir sekmeyi anlatıyordu)
    await session.addShare()
    expect(session.getState().shares.map((s) => [s.surface, s.ordinal])).toEqual([['browser', 1], ['window', 1], ['browser', 3]])
    session.stop('user')
    await session.grab()
    expect(session.getState().shares.map((s) => s.ordinal)).toEqual([1])
  })

  it('streamOf: canlı paylaşımın KENDİ akışı (yeni akış açılmaz); kapanınca null', async () => {
    const { session, streams, md } = multi()
    await session.grab()
    const b = await session.addShare()
    const a = session.getState().shares[0]
    expect(session.streamOf(a.id)).toBe(streams[0])
    expect(session.streamOf(b.shareId)).toBe(streams[1])
    expect(session.streamOf(4242)).toBeNull()
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(2)
    session.stopShare(b.shareId)
    expect(session.streamOf(b.shareId)).toBeNull()
  })

  it('kare okunurken paylaşım biterse okunan kare bırakılır (bellekte kalmaz) ve ended', async () => {
    let finish
    const release = vi.fn()
    const frame = { from: 'Grafana — B' }
    const { session } = multi({ read: vi.fn(() => new Promise((r) => { finish = r })), release })
    // İlk grab okumayı bekler: ilk paylaşımı okumadan açmak için önce okuma bitirilir
    const first = session.grab()
    await tick()
    finish({ from: 'A' })
    await first
    const b = await session.addShare()
    const p = session.grabFrame(b.shareId)
    await tick()
    session.stopShare(b.shareId, 'user')
    finish(frame)
    await expect(p).rejects.toMatchObject({ kind: 'ended' })
    expect(release).toHaveBeenCalledWith(frame)
  })
})
