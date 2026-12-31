import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, screen, waitFor } from '@testing-library/react'
import { render } from './test-utils.jsx'

/* TV modu yeni kritik alarm şeridi (P-D): menünün yoklamasını okur, taban çizgisinde uyarmaz, yanıp söner (hareket
   azaltma tercihinde sönmez), sahiplenilince / çözülünce kalkar, sesi yalnız tıklamayla açar. */

const openAlerts = vi.fn()
vi.mock('../api/client', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, api: { ...mod.api, me: { ...(mod.api?.me || {}), openAlerts: (...a) => openAlerts(...a) } } }
})

import { announceAlertsChanged, getOpenAlertsFeed, resetOpenAlertsFeedForTests, useOpenAlerts } from '../hooks/useOpenAlerts.js'
import TvAlarmStrip, { useTvAlarms } from '../components/mydash/TvAlarmStrip.jsx'
import { closeSound } from '../components/mydash/tvSound.js'
import { emitSessionReset } from '../utils/sessionResetBus.js'

const item = (id, over = {}) => ({
  id, domain: `odeme-${id}.example.com.tr`, alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL',
  created_at: `2026-12-25T08:${String(id).padStart(2, '0')}:00`, acknowledged: false, ...over,
})
const ok = (items, count = items.length) => ({
  success: true, data: { tabs: items.length || count ? { http: { count, unacked: count, items } } : {}, total: count, sampled: false, visible: true },
})

function Nav() { useOpenAlerts(); return null }
function Strip(props) { const alarms = useTvAlarms(); return <TvAlarmStrip alarms={alarms} {...props} /> }
// Gerçek uygulamada menü TV açılmadan çok önce bağlıdır: önce menü, ilk yanıt gelince TV şeridi
function Harness({ tv }) { return <><Nav />{tv && <Strip />}</> }
async function mountTv(first) {
  openAlerts.mockResolvedValueOnce(first)
  const r = render(<Harness tv={false} />)
  await waitFor(() => expect(openAlerts).toHaveBeenCalledTimes(1))
  await act(async () => { await Promise.resolve() })
  r.rerender(<Harness tv />)
  return r
}

function setReducedMotion(on) {
  window.matchMedia = (query) => ({
    matches: on && query.includes('reduce'), media: query, onchange: null,
    addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false,
  })
}

beforeEach(() => {
  resetOpenAlertsFeedForTests()
  openAlerts.mockReset()
  setReducedMotion(false)
})
afterEach(() => {
  closeSound()
  delete window.AudioContext
})

async function nextAnswer(res) {
  openAlerts.mockResolvedValueOnce(res)
  await act(async () => { announceAlertsChanged() })
}

describe('TvAlarmStrip', () => {
  it('menü yoklamasını okur; ilk yanıtta uyarmaz, yeni kritik alarmda şerit + yanıp sönme, sahiplenince kalkar', async () => {
    await mountTv(ok([item(1)]))
    await waitFor(() => expect(getOpenAlertsFeed().data).not.toBeNull())
    expect(getOpenAlertsFeed().publishers).toBe(1)
    expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).toBeNull()
    // TV ayrı yoklama açmadı (yalnız menünün tek isteği)
    expect(openAlerts).toHaveBeenCalledTimes(1)

    await nextAnswer(ok([item(5), item(1)]))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).not.toBeNull())
    const row = document.querySelector('[data-slot="mydash-tv-alarm"]')
    expect(row.getAttribute('data-id')).toBe('5')
    expect(row.textContent).toContain('odeme-5.example.com.tr')
    expect(document.querySelector('[data-slot="mydash-tv-alarm-text"]').textContent).toMatch(/odeme-5\.example\.com\.tr · .+ · \d\d:\d\d$/)
    expect(document.querySelector('[data-slot="mydash-tv-flash"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="mydash-tv-alarm-live"]').textContent).toContain('odeme-5.example.com.tr')

    await nextAnswer(ok([item(5, { acknowledged: true }), item(1)]))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).toBeNull())
  })

  it('hareket azaltma tercihinde yanıp sönmez, yalnız şerit', async () => {
    setReducedMotion(true)
    await mountTv(ok([]))
    await waitFor(() => expect(getOpenAlertsFeed().data).not.toBeNull())
    await nextAnswer(ok([item(3)]))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="mydash-tv-flash"]')).toBeNull()
  })

  it('çözülünce (liste tam, alarm yok) kalkar; kullanıcı kapatabilir; "+N" ve tümünü kapat', async () => {
    await mountTv(ok([]))
    await waitFor(() => expect(getOpenAlertsFeed().data).not.toBeNull())
    await nextAnswer(ok([item(1), item(2), item(3), item(4), item(5)]))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="mydash-tv-alarm"]').length).toBe(3))
    expect(document.querySelector('[data-slot="mydash-tv-alarms-more"]').textContent).toContain('2')
    // kişi adı yok, uzun ad sarar
    const text = document.querySelector('[data-slot="mydash-tv-alarm-text"]')
    expect(text.className).toContain('[overflow-wrap:anywhere]')
    expect(text.className).not.toMatch(/\btruncate\b/)

    await nextAnswer(ok([item(1), item(2), item(3), item(4)]))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-tv-alarms"]').getAttribute('data-count')).toBe('4'))

    fireEvent.click(document.querySelector('[data-slot="mydash-tv-alarm-dismiss"]'))
    expect(document.querySelector('[data-slot="mydash-tv-alarms"]').getAttribute('data-count')).toBe('3')
    fireEvent.click(document.querySelector('[data-slot="mydash-tv-alarms-clear"]'))
    expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).toBeNull()
  })

  it('okunamayan yanıt (görünmez / hata) şerit açmaz ve kayıtları silmez', async () => {
    await mountTv({ success: true, data: { tabs: {}, total: 0, visible: false } })
    await nextAnswer(ok([item(4)]))   // ilk BİLİNEN yanıt = taban → uyarmaz
    await act(async () => { await Promise.resolve() })
    expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).toBeNull()
    await nextAnswer(ok([item(6), item(4)]))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-tv-alarms"]')).not.toBeNull())
    openAlerts.mockRejectedValueOnce(new Error('ağ'))
    await act(async () => { announceAlertsChanged() })
    expect(document.querySelector('[data-slot="mydash-tv-alarm"]').getAttribute('data-id')).toBe('6')
  })

  it('menü yokken (yayıncı 0) kendi yoklamasını açar', async () => {
    openAlerts.mockResolvedValue(ok([]))
    render(<Strip />)
    await waitFor(() => expect(openAlerts).toHaveBeenCalled())
    expect(getOpenAlertsFeed().publishers).toBe(0)
  })

  it('oturum sıfırlanınca ortak akış boşalır', async () => {
    openAlerts.mockResolvedValueOnce(ok([item(1)]))
    render(<Nav />)
    await waitFor(() => expect(getOpenAlertsFeed().data).not.toBeNull())
    act(() => { emitSessionReset() })
    expect(getOpenAlertsFeed().data).toBeNull()
  })

  it('ses açık ama tarayıcı henüz açmadı → bir kez "sesi etkinleştir"; Web Audio yoksa açıklama', async () => {
    const onUnlock = vi.fn()
    const alarms = { state: { ready: true, mark: null, alerted: [], entries: [] }, fresh: { seq: 0, ids: [] }, dismiss: vi.fn() }
    const { rerender } = render(<TvAlarmStrip alarms={alarms} sound soundUnlocked={false} soundAvailable onUnlock={onUnlock} />)
    fireEvent.click(screen.getByRole('button', { name: /enable sound/i }))
    expect(onUnlock).toHaveBeenCalledTimes(1)
    rerender(<TvAlarmStrip alarms={alarms} sound soundUnlocked soundAvailable onUnlock={onUnlock} />)
    expect(document.querySelector('[data-slot="mydash-tv-sound-note"]')).toBeNull()
    rerender(<TvAlarmStrip alarms={alarms} sound soundUnlocked={false} soundAvailable={false} onUnlock={onUnlock} />)
    expect(document.querySelector('[data-slot="mydash-tv-sound-note"]').textContent).toMatch(/cannot play/)
    expect(document.querySelector('[data-slot="mydash-tv-sound-unlock"]')).toBeNull()
    rerender(<TvAlarmStrip alarms={alarms} sound={false} soundUnlocked={false} soundAvailable onUnlock={onUnlock} />)
    expect(document.querySelector('[data-slot="mydash-tv-sound-note"]')).toBeNull()
  })

  it('ses açık ve hazırsa yeni alarmda ton çalar; ses kapalıyken çalmaz', async () => {
    let osc = 0
    window.AudioContext = class {
      constructor() { this.state = 'suspended'; this.currentTime = 0; this.destination = {} }
      resume() { this.state = 'running'; return Promise.resolve() }
      close() { return Promise.resolve() }
      createOscillator() { osc += 1; return { frequency: { setValueAtTime() {} }, connect() {}, start() {}, stop() {} } }
      createGain() { return { gain: { setValueAtTime() {}, exponentialRampToValueAtTime() {} }, connect() {} } }
    }
    const { unlockSound } = await import('../components/mydash/tvSound.js')
    await unlockSound()
    const base = { ready: true, mark: null, alerted: [], entries: [{ id: 1, family: 'http', domain: 'a', alertType: 'HTTP_DOWN', level: 'CRITICAL', createdAt: null }] }
    const { rerender } = render(<TvAlarmStrip alarms={{ state: base, fresh: { seq: 1, ids: [1] }, dismiss() {} }} sound={false} soundUnlocked />)
    expect(osc).toBe(0)
    rerender(<TvAlarmStrip alarms={{ state: base, fresh: { seq: 2, ids: [1] }, dismiss() {} }} sound soundUnlocked />)
    expect(osc).toBe(2)
  })
})
