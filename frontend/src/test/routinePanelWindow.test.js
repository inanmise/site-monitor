import { describe, it, expect, vi } from 'vitest'
import {
  OPEN_ROUTINE_ACK, OPEN_ROUTINE_REQUEST, ROUTINE_VIEW_IMAGES, isRoutineDay, isRoutineDayOpen, isRoutineDaySearch,
  onOpenRoutineRequest, openRoutineInMainWindow, openRoutinePanel, publishRoutinePage, routineDayUrl, routineOpenDecision,
  routinePageOf, routinePanelFromSearch, routinePanelOpenedFor, routinePanelUrl, routinePanelWindowName,
} from '../components/oncallroutine/routinePanelWindow.js'
import {
  OPEN_REPORT_ANSWER_WINDOW_MS, OPEN_RESULT_BLOCKED, OPEN_RESULT_OPENED, PANEL_FEATURES,
} from '../components/techerror/capture/panelWindow.js'
import {
  KIND_PROBLEMS, ROUTINE_IMAGES_CHANNEL, ROUTINE_IMAGES_SYNC_KEY, onProblemsChanged, postProblemsChanged,
} from '../components/oncallroutine/routineImageSync.js'
import { PERSONAL_PREFIXES } from '../utils/personalStorage.js'

/**
 * Nöbet rutini Görsel paneli penceresi ve eşitlemesi (2026-12-03) — kanal raporu panelinin aynı yolu: adres, açma (adla,
 * açık panel yeniden yüklenmez), engellenince yeni sekme adresi, "Ana pencerede aç" iletisi + yanıt, açan pencere tarafının
 * süzgeçleri; eşitleme yalnız takım kimliği taşır, kendi iletisini almaz, damga anahtarı kişisel depoda.
 */
const loc = { pathname: '/', origin: 'http://localhost:3000', search: '' }

describe('adresler', () => {
  it('isRoutineDay: takvimde var olan gün', () => {
    expect(isRoutineDay('2026-12-03')).toBe(true)
    expect(isRoutineDay('2028-02-29')).toBe(true)
    expect(isRoutineDay('2026-02-29')).toBe(false)
    expect(isRoutineDay('2026-13-01')).toBe(false)
    expect(isRoutineDay('2026-12-3')).toBe(false)
    expect(isRoutineDay(null)).toBe(false)
  })

  it('panel / gün adresi, adresin tanınması, pencere adı', () => {
    expect(ROUTINE_VIEW_IMAGES).toBe('images')
    expect(routinePanelUrl(12, '2026-12-03', loc)).toBe('/?tab=oncallroutines&or_view=images&or_team=12&or_day=2026-12-03')
    expect(routinePanelUrl(12, 'dün', loc)).toBe('/?tab=oncallroutines&or_view=images&or_team=12')
    expect(routineDayUrl(12, '2026-12-03', loc)).toBe('/?tab=oncallroutines&or_view=today&or_team=12&or_day=2026-12-03')
    expect(routinePanelFromSearch('?tab=oncallroutines&or_view=images&or_team=12&or_day=2026-12-03'))
      .toEqual({ teamId: '12', day: '2026-12-03' })
    expect(routinePanelFromSearch('?tab=oncallroutines&or_view=images&or_team=12&or_day=2026-02-31'))
      .toEqual({ teamId: '12', day: null })
    expect(routinePanelFromSearch('?tab=oncallroutines&or_view=today&or_team=12')).toBeNull()
    expect(routinePanelFromSearch('?tab=channelreports&or_view=images&or_team=12')).toBeNull()
    expect(routinePanelFromSearch('?tab=oncallroutines&or_view=images&or_team=0')).toBeNull()
    expect(routinePanelFromSearch('?tab=oncallroutines&or_view=images&or_team=1%20OR%201')).toBeNull()
    expect(routinePanelWindowName(12)).toBe('sm-or-images-12')
  })

  it('isRoutineDaySearch (yalnız adres): gün null = bugün = adreste or_day YOK; varsayılan takım adreste yoksa bilinmez', () => {
    // Sayfanın GERÇEK adres biçimleri: bugün or_day yazılmaz, varsayılan takım or_team yazılmaz, bugün görünümü or_view yazmaz
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12', '12')).toBe(true)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12', '12', null)).toBe(true)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12&or_day=2026-12-02', '12', null)).toBe(false)   // geçmiş gündeyken "bugün" istendi
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12&or_day=2026-12-03', '12', '2026-12-03')).toBe(true)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12&or_view=today&or_day=2026-12-03', '12', '2026-12-03')).toBe(true)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12&or_day=2026-12-02', '12', '2026-12-03')).toBe(false)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12&or_view=template', '12')).toBe(false)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=12&or_view=week', '12')).toBe(false)
    expect(isRoutineDaySearch('?tab=oncallroutines&or_team=13', '12')).toBe(false)
    expect(isRoutineDaySearch('?tab=oncallroutines', '12')).toBe(false)                    // varsayılan takım: adresten bilinmez
    expect(isRoutineDaySearch('?tab=dashboard', '12')).toBe(false)
  })

  it('sayfanın yayımladığı konum adresten önce gelir: varsayılan takımın bugünü (or_team / or_day YOK) "zaten orada"', () => {
    const win = { location: { search: '?tab=oncallroutines' } }
    expect(routinePageOf(win)).toBeNull()
    expect(isRoutineDayOpen(win, '12', null)).toBe(false)                     // yayın yokken adres karar verir
    const stop = publishRoutinePage({ teamId: 12, view: 'today', day: null, today: '2026-12-03' }, win)
    expect(routinePageOf(win)).toEqual({ teamId: '12', view: 'today', day: null, today: '2026-12-03' })
    expect(isRoutineDayOpen(win, '12', null)).toBe(true)
    expect(isRoutineDayOpen(win, '12', '2026-12-03')).toBe(true)              // bugünün tarihi = bugün
    expect(isRoutineDayOpen(win, '12', '2026-12-02')).toBe(false)
    expect(isRoutineDayOpen(win, '13', null)).toBe(false)
    // Geçmiş gün seçili
    publishRoutinePage({ teamId: '12', view: 'today', day: '2026-12-02', today: '2026-12-03' }, win)
    expect(isRoutineDayOpen(win, '12', '2026-12-02')).toBe(true)
    expect(isRoutineDayOpen(win, '12', null)).toBe(false)
    // Bugünün tarihi adreste çakılıysa da bugündür
    publishRoutinePage({ teamId: '12', view: 'today', day: '2026-12-03', today: '2026-12-03' }, win)
    expect(isRoutineDayOpen(win, '12', null)).toBe(true)
    // Hafta görünümü bir gün değildir; sekme başka sayfadaysa yayın sayılmaz
    publishRoutinePage({ teamId: '12', view: 'week', day: null, today: '2026-12-03' }, win)
    expect(isRoutineDayOpen(win, '12', null)).toBe(false)
    const stop2 = publishRoutinePage({ teamId: '12', view: 'today', day: null, today: '2026-12-03' }, win)
    expect(isRoutineDayOpen({ ...win, location: { search: '?tab=dashboard' } }, '12', null)).toBe(false)
    // Temizleme yalnız KENDİ değerini siler
    stop()
    expect(routinePageOf(win)).not.toBeNull()
    stop2()
    expect(routinePageOf(win)).toBeNull()
    publishRoutinePage({ teamId: null, view: 'today' }, win)
    expect(routinePageOf(win)).toBeNull()
  })

  it('routineOpenDecision: zaten oradaysa "front" (meşgulken bile, meşgul sorulmaz); değilse meşgul → blocked; yoksa aç (bugün çakılmaz)', () => {
    const win = { location: { search: '?tab=oncallroutines' } }
    publishRoutinePage({ teamId: '12', view: 'today', day: null, today: '2026-12-03' }, win)
    const busy = vi.fn(() => true)
    expect(routineOpenDecision(win, '12', null, busy)).toEqual({ kind: 'front' })
    expect(busy).not.toHaveBeenCalled()
    expect(routineOpenDecision(win, '12', '2026-12-02', busy)).toEqual({ kind: 'blocked' })
    expect(routineOpenDecision(win, '12', '2026-12-02', () => false))
      .toEqual({ kind: 'open', params: { or_team: '12', or_view: 'today', or_day: '2026-12-02' } })
    // Hafta görünümündeyken bugün istendi: bugünün tarihi verilse de adrese yazılmaz
    publishRoutinePage({ teamId: '12', view: 'week', day: null, today: '2026-12-03' }, win)
    expect(routineOpenDecision(win, '12', '2026-12-03', () => false))
      .toEqual({ kind: 'open', params: { or_team: '12', or_view: 'today' } })
    expect(routineOpenDecision(win, '12', null, () => false))
      .toEqual({ kind: 'open', params: { or_team: '12', or_view: 'today' } })
    // Sayfa açık değil (yayın yok, başka sekme)
    expect(routineOpenDecision({ location: { search: '?tab=dashboard' } }, 12, null, () => false))
      .toEqual({ kind: 'open', params: { or_team: '12', or_view: 'today' } })
  })
})

describe('paneli açma', () => {
  it('önce adla boş açılır, sonra panel adresine gider; aynı takımın açık paneli (başka günde de) yeniden yüklenmez', () => {
    const popup = { location: { href: 'about:blank', search: '', replace: vi.fn() }, focus: vi.fn() }
    const win = { location: loc, open: vi.fn(() => popup) }
    expect(routinePanelOpenedFor(12)).toBe(false)
    expect(openRoutinePanel(12, '2026-12-03', win)).toMatchObject({ blocked: false })
    expect(win.open).toHaveBeenCalledWith('', 'sm-or-images-12', PANEL_FEATURES)
    expect(popup.location.replace).toHaveBeenCalledWith('/?tab=oncallroutines&or_view=images&or_team=12&or_day=2026-12-03')
    expect(popup.focus).toHaveBeenCalled()
    expect(routinePanelOpenedFor(12)).toBe(true)
    const search = '?tab=oncallroutines&or_view=images&or_team=12&or_day=2026-12-02'
    const open = { location: { href: `http://x/${search}`, search, replace: vi.fn() }, focus: vi.fn() }
    openRoutinePanel(12, '2026-12-03', { location: loc, open: () => open })
    expect(open.location.replace).not.toHaveBeenCalled()
    expect(open.focus).toHaveBeenCalled()
    // Başka takımın paneli: o takıma geçirilir
    const otherTeam = { location: { href: `http://x/${search}`, search, replace: vi.fn() }, focus: vi.fn() }
    openRoutinePanel(34, '2026-12-03', { location: loc, open: () => otherTeam })
    expect(otherTeam.location.replace).toHaveBeenCalledWith('/?tab=oncallroutines&or_view=images&or_team=34&or_day=2026-12-03')
  })

  it('açılır pencere engellenince blocked + yeni sekme adresi', () => {
    expect(openRoutinePanel(12, null, { location: loc, open: () => null }))
      .toEqual({ blocked: true, url: '/?tab=oncallroutines&or_view=images&or_team=12' })
    expect(openRoutinePanel(12, null, { location: loc, open: () => { throw new Error('x') } }).blocked).toBe(true)
  })
})

/** Olay dinleyicili sahte pencere (postMessage yanıtı `dispatch` ile gelir). */
function fakeWin(opener) {
  const ls = new Set()
  return {
    location: loc, opener, open: vi.fn(),
    addEventListener: (_t, fn) => ls.add(fn), removeEventListener: (_t, fn) => ls.delete(fn),
    dispatch: (e) => [...ls].forEach((fn) => fn(e)),
    listeners: () => ls.size,
  }
}

describe('"Ana pencerede aç"', () => {
  it('açan pencereye takım + gün iletisi gider; "açıldı" yanıtında adres değişmez; "blocked" yanıtı panele döner', async () => {
    const opener = { closed: false, focus: vi.fn(), postMessage: vi.fn(),
      location: { origin: loc.origin, search: '?tab=dashboard', assign: vi.fn() } }
    const win = fakeWin(opener)
    opener.postMessage.mockImplementation((msg, origin) => win.dispatch({ origin, data: { type: OPEN_ROUTINE_ACK, rid: msg.rid, result: OPEN_RESULT_OPENED } }))
    await expect(openRoutineInMainWindow(12, '2026-12-03', win)).resolves.toBe('opener')
    expect(opener.postMessage).toHaveBeenCalledWith(
      { type: OPEN_ROUTINE_REQUEST, rid: expect.any(String), teamId: '12', day: '2026-12-03', sentAt: expect.any(Number) }, loc.origin)
    expect(opener.location.assign).not.toHaveBeenCalled()
    expect(win.listeners()).toBe(0)
    opener.postMessage.mockImplementation((msg, origin) => win.dispatch({ origin, data: { type: OPEN_ROUTINE_ACK, rid: msg.rid, result: OPEN_RESULT_BLOCKED } }))
    await expect(openRoutineInMainWindow(12, '2026-12-03', win)).resolves.toBe('blocked')
    expect(opener.location.assign).not.toHaveBeenCalled()
  })

  it('açan pencere yanıt vermezse süre sonunda gün adresine gidilir; zaten o gündeyse yalnız öne gelir; kapalı açan → yeni sekme', async () => {
    const opener = { closed: false, focus: vi.fn(), postMessage: vi.fn(),
      location: { origin: loc.origin, search: '?tab=dashboard', assign: vi.fn() } }
    await expect(openRoutineInMainWindow(12, '2026-12-03', fakeWin(opener), { timeoutMs: 10 })).resolves.toBe('assign')
    expect(opener.location.assign).toHaveBeenCalledWith('/?tab=oncallroutines&or_view=today&or_team=12&or_day=2026-12-03')
    const there = { closed: false, focus: vi.fn(), postMessage: vi.fn(),
      location: { origin: loc.origin, search: '?tab=oncallroutines&or_team=12&or_day=2026-12-03', assign: vi.fn() } }
    await expect(openRoutineInMainWindow(12, '2026-12-03', fakeWin(there), { timeoutMs: 10 })).resolves.toBe('assign')
    expect(there.location.assign).not.toHaveBeenCalled()
    expect(there.focus).toHaveBeenCalled()
    // Varsayılan takımın bugünü: adreste or_team / or_day yok — açan pencerenin yayımladığı konum "zaten orada" der, sayfa
    // yeniden yüklenmez (yazma kutusundaki kaydedilmemiş metin kaybolmaz)
    const home = { closed: false, focus: vi.fn(), postMessage: vi.fn(),
      location: { origin: loc.origin, search: '?tab=oncallroutines', assign: vi.fn() } }
    publishRoutinePage({ teamId: '12', view: 'today', day: null, today: '2026-12-03' }, home)
    await expect(openRoutineInMainWindow(12, null, fakeWin(home), { timeoutMs: 10 })).resolves.toBe('assign')
    expect(home.location.assign).not.toHaveBeenCalled()
    expect(home.focus).toHaveBeenCalled()
    const closed = fakeWin({ closed: true })
    await expect(openRoutineInMainWindow(12, null, closed)).resolves.toBe('tab')
    expect(closed.open).toHaveBeenCalledWith('/?tab=oncallroutines&or_view=today&or_team=12', '_blank', 'noopener')
  })

  it('açan pencere tarafı: yalnız aynı kökenden geçerli takım kimliği; geçersiz gün düşer; geç istek yanıtsız; kanal raporu iletisi sayılmaz', () => {
    const win = fakeWin(null)
    const run = vi.fn()
    const handler = vi.fn(() => ({ result: OPEN_RESULT_OPENED, run }))
    const off = onOpenRoutineRequest(handler, win, { now: () => 10_000 })
    const source = { postMessage: vi.fn() }
    const req = (over = {}) => ({ origin: loc.origin, source,
      data: { type: OPEN_ROUTINE_REQUEST, rid: 'r1', teamId: '12', day: '2026-12-03', sentAt: 9_900, ...over } })
    win.dispatch(req())
    expect(handler).toHaveBeenCalledWith({ teamId: '12', day: '2026-12-03' })
    expect(source.postMessage).toHaveBeenCalledWith({ type: OPEN_ROUTINE_ACK, rid: 'r1', result: OPEN_RESULT_OPENED }, loc.origin)
    expect(run).toHaveBeenCalledTimes(1)
    win.dispatch(req({ day: '2026-02-31' }))
    expect(handler).toHaveBeenLastCalledWith({ teamId: '12', day: null })
    win.dispatch({ ...req(), origin: 'https://qlik.example' })
    win.dispatch(req({ teamId: '12; DROP' }))
    win.dispatch(req({ teamId: '0' }))
    win.dispatch(req({ type: 'sm-te-open-report' }))
    win.dispatch(req({ sentAt: 10_000 - OPEN_REPORT_ANSWER_WINDOW_MS - 1 }))
    expect(handler).toHaveBeenCalledTimes(2)
    off()
    expect(win.listeners()).toBe(0)
  })
})

describe('eşitleme', () => {
  it('öteki pencerenin iletisi (aynı takım) teslim edilir; başka takım ve kendi iletisi teslim edilmez; ileti yalnız takım + tür', async () => {
    const other = new BroadcastChannel(ROUTINE_IMAGES_CHANNEL)
    const got = []
    other.onmessage = (e) => got.push(e.data)
    const cb = vi.fn()
    const off = onProblemsChanged(12, cb)
    other.postMessage({ teamId: '12', kind: KIND_PROBLEMS, from: 'baska-pencere', at: 1 })
    other.postMessage({ teamId: '34', kind: KIND_PROBLEMS, from: 'baska-pencere', at: 1 })
    other.postMessage({ teamId: '12', kind: 'images-changed', from: 'baska-pencere', at: 1 })
    await new Promise((r) => setTimeout(r, 30))
    expect(cb).toHaveBeenCalledTimes(1)
    postProblemsChanged(12)
    await new Promise((r) => setTimeout(r, 30))
    expect(cb).toHaveBeenCalledTimes(1)          // kendi iletisi
    expect(got).toEqual([{ teamId: '12', kind: KIND_PROBLEMS, from: expect.any(String), at: expect.any(Number) }])
    off()
    other.close()
  })

  it('takım kimliği yoksa ileti gönderilmez, abonelik açılmaz; damga anahtarı kişisel depolama önekinde (çıkışta silinir)', () => {
    expect(() => postProblemsChanged(null)).not.toThrow()
    expect(typeof onProblemsChanged('', () => {})).toBe('function')
    expect(PERSONAL_PREFIXES.some((p) => ROUTINE_IMAGES_SYNC_KEY.startsWith(p))).toBe(true)
  })
})
