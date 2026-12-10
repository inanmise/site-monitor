import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { renderHook, act } from '@testing-library/react'
import { LangProvider } from '../i18n/index.jsx'

/**
 * Masaüstü bildirimi kancası (D2, 2026-12-03 — öneri 5): yalnız sekme gizliyken ve yalnız YENİ alarm açılışları; ilk
 * liste taban; öğe başına bir kez (gösterilenler kümesi sekmeler arası); başka sekme görünürken bildirilmez ama sekmenin
 * KENDİ damgası gizlenince silinir; kişisel sessiz saate uyulur; tıklama alarmı açar ve okundu sayar; tercih kapalıyken
 * hiçbir şey gösterilmez.
 */
const nav = vi.hoisted(() => ({ calls: [] }))
vi.mock('../utils/navigate.js', () => ({ navigateTo: (...a) => nav.calls.push(a) }))

import { useInboxSignals } from '../components/inbox/useInboxSignals.js'
import { setDesktopPref, setTitlePref, setQuietWindow, readShown, markTabVisible, VISIBLE_STAMP_KEY } from '../utils/notifyPrefs.js'

const shown = []
function installNotification(permission = 'granted') {
  shown.length = 0
  const N = vi.fn(function Notification(title, opts) {
    this.title = title
    this.opts = opts
    this.close = vi.fn()
    shown.push(this)
  })
  N.permission = permission
  N.requestPermission = vi.fn(async () => N.permission)
  Object.defineProperty(window, 'Notification', { configurable: true, writable: true, value: N })
  return N
}
let visibility = 'visible'
function setVisibility(v) {
  visibility = v
  act(() => { document.dispatchEvent(new Event('visibilitychange')) })
}

const alertItem = (key, level = 'CRITICAL', extra = {}) => ({
  key, kind: 'alert_open', level, title: 'Alarm ' + key, monitor_name: 'İzleme ' + key, team_name: 'Takım A',
  tab: 'alerthistory', params: { alert: key }, ...extra,
})

function mount(initial) {
  const markRead = vi.fn()
  const load = vi.fn(async () => {})
  const hook = renderHook((props) => useInboxSignals(props), {
    wrapper: ({ children }) => <LangProvider>{children}</LangProvider>,
    initialProps: {
      username: 'ali', items: initial, seen: new Set(), dismissed: new Set(), unreadCount: initial?.length ?? 0, load, markRead,
    },
  })
  const update = (items) => hook.rerender({
    username: 'ali', items, seen: new Set(), dismissed: new Set(), unreadCount: items.length, load, markRead,
  })
  return { ...hook, update, markRead, load }
}

beforeEach(() => {
  localStorage.clear()
  nav.calls.length = 0
  visibility = 'visible'
  Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => visibility })
  setQuietWindow(null)
})
afterEach(() => {
  delete window.Notification
  delete document.visibilityState
})

describe('useInboxSignals — masaüstü bildirimi', () => {
  it('tercih KAPALIYKEN hiçbir bildirim yok (varsayılan)', () => {
    installNotification('granted')
    const h = mount([alertItem('a')])
    setVisibility('hidden')
    h.update([alertItem('a'), alertItem('b')])
    expect(shown).toHaveLength(0)
  })

  it('ilk liste taban; gizli sekmede gelen YENİ kritik alarm bir kez bildirilir, tıklama alarmı açar ve okundu sayar', () => {
    installNotification('granted')
    setDesktopPref({ on: true, minLevel: 'CRITICAL' })
    const h = mount([alertItem('a')])
    setVisibility('hidden')
    h.update([alertItem('a'), alertItem('b')])
    expect(shown).toHaveLength(1)
    expect(shown[0].title).toBe('Alarm b')
    expect(shown[0].opts.tag).toBe('b')
    expect(shown[0].opts.body).toMatch(/İzleme b/)
    expect(readShown('ali').has('b')).toBe(true)
    act(() => { shown[0].onclick() })
    expect(nav.calls).toEqual([['alerthistory', { alert: 'b' }]])
    expect(h.markRead).toHaveBeenCalledWith(['b'])
    // aynı öğe tekrar gelince ikinci bildirim yok
    h.update([alertItem('a'), alertItem('b'), alertItem('c', 'WARNING')])
    expect(shown).toHaveLength(1)
  })

  it('başka sekmede gösterilmiş öğe (paylaşılan küme) bu sekmede tekrar bildirilmez', () => {
    installNotification('granted')
    setDesktopPref({ on: true, minLevel: 'HIGH' })
    const h = mount([])
    setVisibility('hidden')
    localStorage.setItem('sm.notify.shown:ali', JSON.stringify(['x']))
    h.update([alertItem('x'), alertItem('y', 'HIGH')])
    expect(shown.map((n) => n.title)).toEqual(['Alarm y'])
  })

  it('başka bir sekme görünürken bildirim yok (öğeler tabana katılır); sekmenin KENDİ damgası gizlenince silinir', () => {
    installNotification('granted')
    setDesktopPref({ on: true, minLevel: 'CRITICAL' })
    const h = mount([])
    // görünürken kendi damgasını yazdı; gizlenince siler → ilk yoklamada bildirim gider
    expect(localStorage.getItem(VISIBLE_STAMP_KEY)).not.toBeNull()
    setVisibility('hidden')
    expect(localStorage.getItem(VISIBLE_STAMP_KEY)).toBeNull()
    h.update([alertItem('a')])
    expect(shown).toHaveLength(1)
    // şimdi BAŞKA bir sekme görünür (taze damga): yeni öğe bildirilmez, sonra da bildirilmez
    markTabVisible()
    h.update([alertItem('a'), alertItem('b')])
    expect(shown).toHaveLength(1)
    localStorage.removeItem(VISIBLE_STAMP_KEY)
    h.update([alertItem('a'), alertItem('b'), alertItem('c')])
    expect(shown.map((n) => n.title)).toEqual(['Alarm a', 'Alarm c'])
  })

  it('başka sekmenin damgası, bu sekme gizlenince SİLİNMEZ', () => {
    installNotification('granted')
    setDesktopPref({ on: true, minLevel: 'CRITICAL' })
    mount([])
    localStorage.setItem(VISIBLE_STAMP_KEY, String(Date.now() + 5))   // diğer sekme daha sonra yazdı
    setVisibility('hidden')
    expect(localStorage.getItem(VISIBLE_STAMP_KEY)).not.toBeNull()
  })

  it('seçilen seviyenin altı ve alarm dışı öğeler bildirilmez', () => {
    installNotification('granted')
    setDesktopPref({ on: true, minLevel: 'CRITICAL' })
    const h = mount([])
    setVisibility('hidden')
    h.update([alertItem('w', 'WARNING'), alertItem('h', 'HIGH'), { key: 'r', kind: 'weekly_due', level: 'CRITICAL', title: 'r' }])
    expect(shown).toHaveLength(0)
  })

  it('kişisel sessiz saatte ertelenen seviye gösterilmez ve sonradan da gösterilmez; kritik gösterilir', () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-07T09:00:00Z'))   // 12:00 İstanbul
    try {
      installNotification('granted')
      setDesktopPref({ on: true, minLevel: 'WARNING' })
      setQuietWindow({ start: '08:00', end: '20:00', days: [], min_level: 'HIGH' })
      const h = mount([])
      setVisibility('hidden')
      h.update([alertItem('w', 'WARNING'), alertItem('k', 'CRITICAL')])
      expect(shown.map((n) => n.title)).toEqual(['Alarm k'])
      setQuietWindow(null)
      h.update([alertItem('w', 'WARNING'), alertItem('k', 'CRITICAL'), alertItem('z', 'CRITICAL')])
      expect(shown.map((n) => n.title)).toEqual(['Alarm k', 'Alarm z'])
    } finally { vi.useRealTimers() }
  })

  it('izin verilmemişse (default / denied) hiçbir bildirim kurulmaz', () => {
    installNotification('denied')
    setDesktopPref({ on: true, minLevel: 'CRITICAL' })
    const h = mount([])
    setVisibility('hidden')
    h.update([alertItem('a')])
    expect(window.Notification).not.toHaveBeenCalled()
  })

  it('gizli sekmede liste 60 sn\'de bir yeniden okunur; görünürken bu kanca okumaz', () => {
    vi.useFakeTimers()
    try {
      installNotification('granted')
      setDesktopPref({ on: true, minLevel: 'CRITICAL' })
      const h = mount([])
      act(() => { vi.advanceTimersByTime(61_000) })
      expect(h.load).not.toHaveBeenCalled()
      setVisibility('hidden')
      act(() => { vi.advanceTimersByTime(61_000) })
      expect(h.load).toHaveBeenCalledTimes(1)
      h.unmount()
    } finally { vi.useRealTimers() }
  })
  it('aynı turda beşten fazla yeni alarm: 4 tek tek + kalanı TEK özet bildirim (hiçbiri sessizce kaybolmaz); özet açık alarmları açar', () => {
    installNotification('granted')
    setDesktopPref({ on: true, minLevel: 'CRITICAL' })
    const h = mount([])
    setVisibility('hidden')
    const items = ['a', 'b', 'c', 'd', 'e', 'f', 'g'].map((k) => alertItem(k))
    h.update(items)
    expect(shown).toHaveLength(5)
    const summary = shown.find((n) => n.opts.tag === 'sm-notify-more')
    expect(summary.title).toMatch(/3/)
    expect(shown.filter((n) => n.opts.tag !== 'sm-notify-more').map((n) => n.title)).toEqual(['Alarm a', 'Alarm b', 'Alarm c', 'Alarm d'])
    act(() => { summary.onclick() })
    expect(nav.calls).toEqual([['alerthistory', { view: 'open' }]])
    // tam 5 alarmda özet yok, hepsi tek tek
    shown.length = 0
    h.update([...items, ...['p', 'q', 'r', 's', 't'].map((k) => alertItem(k))])
    expect(shown).toHaveLength(5)
    expect(shown.some((n) => n.opts.tag === 'sm-notify-more')).toBe(false)
  })

  it('yalnız sekme başlığı sayısı açıkken de gizli sekmede liste yoklanır (sayı donmaz); ikisi de kapalıysa yoklanmaz', () => {
    vi.useFakeTimers()
    try {
      const off = mount([])
      setVisibility('hidden')
      act(() => { vi.advanceTimersByTime(61_000) })
      expect(off.load).not.toHaveBeenCalled()
      off.unmount()
      setTitlePref(true)
      const on = mount([])
      act(() => { vi.advanceTimersByTime(61_000) })
      expect(on.load).toHaveBeenCalledTimes(1)
      on.unmount()
    } finally { vi.useRealTimers() }
  })
})
