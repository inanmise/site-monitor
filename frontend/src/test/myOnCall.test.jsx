import { describe, it, expect, vi, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({ me: { myOnCall: vi.fn(), saveOnCallReminder: vi.fn() } }),
}))
const downloads = vi.hoisted(() => [])
vi.mock('../utils/csvExport.js', async (orig) => ({
  ...(await orig()),
  downloadBlob: vi.fn((name, blob) => { downloads.push({ name, blob }); return true }),
}))
import { api } from '../api/client'
import MyOnCallCard from '../components/myactivity/MyOnCallCard.jsx'
import {
  REMINDER_MINUTES, buildOnCallIcs, changedReminder, formatSlotTime, isUnsupported, readMine, reminderProblem, utcStamp,
} from '../components/myactivity/myOnCallModel.js'

/**
 * "Nöbetlerim" (İ3 §12, 2026-12-03): model sunucuyla aynı (dakika listesi), .ics yalnız kişinin kendi dilimleri (zamanlı,
 * UTC, kararlı UID, kişi verisi yok, 75 oktet katlama), Türkiye saati; kart: liste / boş / okunamadı / eski sunucu, hatırlatma
 * formu yalnız değişen alanları gönderir, kanal şartı alanın altında.
 */
const JAVA = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/oncall/OnCallStartReminderService.java'), 'utf8')
const LONG_TEAM = 'Ödeme Sistemleri ve Kart Operasyonları Takımı (Genel Müdürlük / İstanbul Avrupa Yakası Bölge Müdürlüğü)'
const t = (k, ...a) => `${k}|${a.join('|')}`

const DATA = {
  days: 60, from: '2026-12-05T00:00:00Z', truncated: false, reminder_minutes: [15, 30, 60, 120, 240, 480],
  reminder: { enabled: false, minutes_before: 60, push: true, mail: false },
  slots: [
    { team_id: 5, team_name: LONG_TEAM, starts_at: '2026-12-07T06:00:00Z', ends_at: '2026-12-14T06:00:00Z', override: false, in_progress: true },
    { team_id: 8, team_name: 'Ağ', starts_at: '2026-12-16T06:00:00Z', ends_at: '2026-12-17T06:00:00Z', override: true, in_progress: false },
  ],
}

describe('myOnCallModel', () => {
  it('dakika listesi OnCallStartReminderService.MINUTES ile birebir', () => {
    const java = JAVA.match(/MINUTES = List\.of\(([^)]*)\)/)[1].split(',').map((x) => Number(x.trim()))
    expect(REMINDER_MINUTES).toEqual(java)
  })

  it('Türkiye saati: 06:00Z her tarayıcı diliminde 09:00 yazılır', () => {
    expect(formatSlotTime('2026-12-07T06:00:00Z', 'tr-TR')).toContain('09:00')
    expect(formatSlotTime('2026-12-07T06:00:00Z', 'en-GB')).toContain('09:00')
    expect(formatSlotTime('bozuk', 'tr-TR')).toBeNull()
    expect(formatSlotTime(null, 'tr-TR')).toBeNull()
  })

  it('.ics: zamanlı UTC olaylar, kararlı UID, kişi verisi yok, katlama ≤ 75 oktet, bozuk satır atlanır', () => {
    const { ics, count } = buildOnCallIcs([...DATA.slots, { team_id: 9, starts_at: 'x', ends_at: 'y' },
      { team_id: 9, starts_at: '2026-12-20T06:00:00Z', ends_at: '2026-12-19T06:00:00Z' }], t, new Date('2026-12-03T10:00:00Z'))
    expect(count).toBe(2)
    expect(ics).toContain('DTSTART:20261207T060000Z')
    expect(ics).toContain('DTEND:20261214T060000Z')
    expect(ics).toContain('UID:oncall-5-20261207T060000Z@site-monitor')
    expect(ics).toContain('UID:oncall-8-20261216T060000Z@site-monitor')
    expect(ics).not.toMatch(/VALUE=DATE/)
    expect(ics).not.toMatch(/@example\.com|ATTENDEE|ORGANIZER|TEL:/)
    expect(ics).toContain('myoncall.ics.override')
    const enc = new TextEncoder()
    for (const line of ics.split('\r\n')) expect(enc.encode(line).length).toBeLessThanOrEqual(75)
    expect(ics.endsWith('END:VCALENDAR\r\n')).toBe(true)
    expect(utcStamp('2026-12-07T06:00:00Z')).toBe('20261207T060000Z')
  })

  it('form: yalnız değişen alanlar; açıkken kanal şartı; eski sunucu tanıma; okuma güvenli varsayılan', () => {
    const saved = readMine(DATA).reminder
    expect(saved).toEqual({ enabled: false, minutes: 60, push: true, mail: false })
    expect(changedReminder(saved, saved)).toEqual({})
    expect(changedReminder({ ...saved, enabled: true, minutes: 30 }, saved)).toEqual({ enabled: true, minutes_before: 30 })
    expect(reminderProblem({ enabled: true, push: false, mail: false })).toBe('channels')
    expect(reminderProblem({ enabled: false, push: false, mail: false })).toBeNull()
    expect(isUnsupported({ success: false, status: 405 })).toBe(true)
    expect(isUnsupported({ success: false, status: 404, code: 'NOT_FOUND' })).toBe(true)
    expect(isUnsupported({ success: false, status: 500 })).toBe(false)
    expect(readMine({}).reminder.enabled).toBe(false)
    expect(readMine({ reminder: { enabled: 'yes' } }).reminder.enabled).toBe(false)
  })
})

describe('MyOnCallCard', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    downloads.length = 0
    api.me.myOnCall.mockResolvedValue({ success: true, data: DATA })
  })

  it('dilimler: uzun takım adı tam, sürüyor / yer değiştirme rozeti; .ics indirilir', async () => {
    render(<MyOnCallCard />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="my-oncall-slot"]').length).toBe(2))
    expect(screen.getByText(LONG_TEAM)).toBeInTheDocument()
    expect(document.querySelector('[data-in-progress="true"]').textContent).toMatch(/Sürüyor|In progress/)
    expect(screen.getByText(/Yer değiştirme|Override/)).toBeInTheDocument()
    fireEvent.click(document.querySelector('[data-slot="my-oncall-ics"]'))
    await waitFor(() => expect(downloads.length).toBe(1))
    expect(downloads[0].name).toMatch(/\.ics$/)
    expect(await downloads[0].blob.text()).toContain('DTSTART:20261207T060000Z')
  })

  it('uzun liste standart sayfalamayla: 12 dilim → ilk sayfa 10, ikinci sayfa 2; "tümünü göster" açılımı yok', async () => {
    const slots = Array.from({ length: 12 }, (_, i) => ({
      team_id: 100 + i, team_name: `Takım ${i + 1}`, starts_at: `2026-12-${String(10 + i).padStart(2, '0')}T06:00:00Z`,
      ends_at: `2026-12-${String(11 + i).padStart(2, '0')}T06:00:00Z`, override: false, in_progress: false,
    }))
    api.me.myOnCall.mockResolvedValue({ success: true, data: { ...DATA, slots } })
    render(<MyOnCallCard />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="my-oncall-slot"]').length).toBe(10))
    const bar = document.querySelector('[data-slot="pagination-bar"]')
    expect(bar).not.toBeNull()
    expect(screen.queryByRole('button', { name: /tümünü göster|show all/i })).toBeNull()
    fireEvent.click(within(bar).getByRole('button', { name: /^(Sayfa|Page) 2$/ }))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="my-oncall-slot"]').length).toBe(2))
    expect(screen.getByText('Takım 12')).toBeInTheDocument()
  })

  it('kısa listede sayfalama çubuğu yok', async () => {
    render(<MyOnCallCard />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="my-oncall-slot"]').length).toBe(2))
    expect(document.querySelector('[data-slot="pagination-bar"]')).toBeNull()
  })

  it('boş liste: "nöbetiniz görünmüyor"; .ics düğmesi yok', async () => {
    api.me.myOnCall.mockResolvedValue({ success: true, data: { ...DATA, slots: [] } })
    render(<MyOnCallCard />)
    expect(await screen.findByText(/nöbetiniz görünmüyor|No on-call shifts/)).toBeInTheDocument()
    expect(document.querySelector('[data-slot="my-oncall-ics"]')).toBeNull()
  })

  it('okuma hatası: "okunamadı" + yeniden dene (asla boş liste); eski sunucu 405 kısa not', async () => {
    api.me.myOnCall.mockResolvedValueOnce({ success: false, status: 500, error: 'boom' })
    const { unmount } = render(<MyOnCallCard />)
    const retry = await screen.findByRole('button', { name: /tekrar dene|try again/i })
    expect(screen.queryByText(/nöbetiniz görünmüyor|No on-call shifts/)).toBeNull()
    fireEvent.click(retry)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="my-oncall-slot"]').length).toBe(2))
    unmount()
    api.me.myOnCall.mockResolvedValueOnce({ success: false, status: 405 })
    render(<MyOnCallCard />)
    await waitFor(() => expect(document.querySelector('[data-slot="my-oncall"]').getAttribute('data-state')).toBe('unsupported'))
  })

  it('hatırlatma: açıp 30 dk + e-posta seç → yalnız değişen alanlar gider; kayıt sonrası düğme kapanır', async () => {
    api.me.saveOnCallReminder.mockResolvedValue({ success: true, changed: true,
      data: { enabled: true, minutes_before: 30, push: true, mail: true } })
    render(<MyOnCallCard />)
    const section = await waitFor(() => { const s = document.querySelector('[data-slot="my-oncall-reminder"]'); expect(s).not.toBeNull(); return s })
    const save = section.querySelector('[data-slot="my-oncall-rem-save"]')
    expect(save).toBeDisabled()
    fireEvent.click(within(section).getByRole('switch'))
    fireEvent.change(within(section).getByRole('combobox'), { target: { value: '30' } })
    fireEvent.click(within(section).getByRole('checkbox', { name: /e-posta|e-mail/i }))
    fireEvent.click(save)
    await waitFor(() => expect(api.me.saveOnCallReminder).toHaveBeenCalledWith({ enabled: true, minutes_before: 30, mail: true }))
    await waitFor(() => expect(section.querySelector('[data-slot="my-oncall-rem-save"]')).toBeDisabled())
  })

  it('açıkken iki kanal da kapalı: istek GİTMEZ, hata kanalların altında; sunucu alan hatası da altta', async () => {
    render(<MyOnCallCard />)
    const section = await waitFor(() => { const s = document.querySelector('[data-slot="my-oncall-reminder"]'); expect(s).not.toBeNull(); return s })
    fireEvent.click(within(section).getByRole('switch'))
    fireEvent.click(within(section).getByRole('checkbox', { name: /push/i }))
    fireEvent.click(section.querySelector('[data-slot="my-oncall-rem-save"]'))
    expect(await within(section).findByRole('alert')).toHaveTextContent(/en az bir kanal|at least one channel/i)
    expect(api.me.saveOnCallReminder).not.toHaveBeenCalled()
    expect(within(section).getByRole('checkbox', { name: /push/i })).toHaveAttribute('aria-invalid', 'true')

    api.me.saveOnCallReminder.mockResolvedValue({ success: false, status: 400, field: 'minutes_before', error: 'Listedeki değerlerden biri olmalı' })
    fireEvent.click(within(section).getByRole('checkbox', { name: /push/i }))
    fireEvent.click(section.querySelector('[data-slot="my-oncall-rem-save"]'))
    expect(await within(section).findByText('Listedeki değerlerden biri olmalı')).toBeInTheDocument()
    expect(within(section).getByRole('combobox')).toHaveAttribute('aria-invalid', 'true')
  })
})
