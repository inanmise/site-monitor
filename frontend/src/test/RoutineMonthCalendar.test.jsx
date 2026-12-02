import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri aylık takvimi (2026-12-03). Pinlenenler:
 *  - açılınca seçili günün ayı okunur (ayın sonu bugünden ileride değilse tam ay; ileriyse bugüne kadar);
 *  - gün hücreleri durum (nokta), resmî tatil (bayrak + amber, aynı ay tatil listesi) ve hafta sonu (soluk) taşır;
 *  - güne tıklamak `onSelect(gün)` çağırır ve pencereyi kapatır; gelecek gün açılmaz;
 *  - ok / PageUp tuşları odağı gezdirir, ay değişince o ay okunur; aylar arası dönüş önbellekten (yeniden okuma yok);
 *  - okunamayan ay "okunamadı + yeniden dene" der, günler yine seçilebilir; geç yanıt yeni ayın üstüne yazılmaz;
 *  - ay okları: bugünün ayından ileri gidilmez, 24 ay öncesinden geri gidilmez; rutinin başlangıcı (yeniden açmada bugüne
 *    kayar) sınır değildir;
 *  - ay her zaman TAM okunur (yaklaşan tatiller ve hafta sonları da görünür, gelecek gün seçilemez);
 *  - ay dışı boş hücreler ağaçta kalır (sütun başlığı eşleşmesi kaymaz); gelecek güne tıklamak gezici odağı taşımaz.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  getRecentFailures: () => [],
  api: withApiFallback({ oncallRoutines: { calendar: vi.fn() } }),
}))

import { api } from '../api/client'
import RoutineMonthCalendar, { MAX_MONTHS_BACK } from '../components/oncallroutine/RoutineMonthCalendar.jsx'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'

const TODAY = '2026-11-26'
const cal = () => api.oncallRoutines.calendar
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const day = (d) => document.querySelector(`[data-slot="or-cal-day"][data-date="${d}"]`)
const ok = (data) => ({ success: true, data })

function monthDays(from, to, over = {}) {
  const out = []
  for (let d = new Date(`${from}T00:00:00Z`); d.toISOString().slice(0, 10) <= to; d = new Date(d.getTime() + 86_400_000)) {
    const iso = d.toISOString().slice(0, 10)
    const wd = ((d.getUTCDay() + 6) % 7) + 1
    const base = wd >= 6
      ? { date: iso, workday: false, non_workday_reason: 'WEEKEND', holiday_name: null, status: 'NOT_WORKDAY', required: 0 }
      : { date: iso, workday: true, non_workday_reason: null, holiday_name: null, status: 'COMPLETED', required: 5, done: 5, skipped: 0 }
    out.push({ ...base, ...(over[iso] || {}) })
  }
  return out
}

function calendarResponse(from, to, over) {
  return ok({ from, to, today: TODAY, routine_since: '2026-09-01', days: monthDays(from, to, over) })
}

function Harness({ date = TODAY, onSelect = vi.fn(), initialOpen = true }) {
  const [open, setOpen] = useState(initialOpen)
  return (
    <div>
      <span data-slot="h-open">{String(open)}</span>
      <RoutineMonthCalendar teamId={7} date={date} today={TODAY} open={open} onOpenChange={setOpen} onSelect={onSelect} />
    </div>
  )
}

beforeEach(() => {
  cal().mockReset()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  cal().mockImplementation((team, { from, to }) => Promise.resolve(calendarResponse(from, to, {
    '2026-10-29': { workday: false, non_workday_reason: 'HOLIDAY', holiday_name: 'Cumhuriyet Bayramı', status: 'NOT_WORKDAY', required: 0 },
    '2026-11-25': { status: 'INCOMPLETE', done: 3 },
    '2026-11-26': { status: 'OPEN', done: 1 },
  })))
})

describe('RoutineMonthCalendar', () => {
  it('açılınca seçili günün ayını okur (bugüne kadar); hücreler durum, bugün ve seçili gün taşır', async () => {
    render(<Harness />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(cal()).toHaveBeenCalledTimes(1)
    // Tam ay: yaklaşan günler (tatil, hafta sonu) de okunur — gelecek gün yine seçilemez
    expect(cal()).toHaveBeenCalledWith(7, expect.objectContaining({ from: '2026-11-01', to: '2026-11-30' }))
    expect(slot('or-cal').dataset.month).toBe('2026-11')
    expect(slot('or-cal-title').textContent.toLocaleLowerCase('tr-TR')).toBe('kasım 2026')
    expect(document.querySelectorAll('[data-slot="or-cal-day"]')).toHaveLength(30)
    expect(day('2026-11-25').dataset.status).toBe('INCOMPLETE')
    expect(day('2026-11-26').dataset.today).toBe('true')
    expect(day('2026-11-26').dataset.selected).toBe('true')
    expect(day('2026-11-26').getAttribute('aria-current')).toBe('date')
    expect(day('2026-11-22').dataset.kind).toBe('WEEKEND')
    expect(day('2026-11-22').dataset.status).toBe('NOT_WORKDAY')
    // Gelecek gün: kapalı (aria-disabled) ve "henüz gelmedi"
    expect(day('2026-11-27').dataset.future).toBe('true')
    expect(day('2026-11-27').getAttribute('aria-disabled')).toBe('true')
    expect(day('2026-11-27').getAttribute('aria-label')).toContain(TR['or.cal.future'])
    // Odak seçili günde (gezici tabindex)
    expect(day('2026-11-26').tabIndex).toBe(0)
    expect(day('2026-11-25').tabIndex).toBe(-1)
  })

  it('güne tıklamak onSelect çağırır ve pencereyi kapatır; gelecek gün hiçbir şey yapmaz', async () => {
    const onSelect = vi.fn()
    render(<Harness onSelect={onSelect} />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    fireEvent.click(day('2026-11-27'))
    expect(onSelect).not.toHaveBeenCalled()
    fireEvent.click(day('2026-11-18'))
    expect(onSelect).toHaveBeenCalledWith('2026-11-18')
    await waitFor(() => expect(slot('h-open').textContent).toBe('false'))
  })

  it('resmî tatil: bayrak, amber hücre, ekran okuyucu adı ve ayın tatil listesi', async () => {
    render(<Harness date="2026-10-20" />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(cal()).toHaveBeenCalledWith(7, expect.objectContaining({ from: '2026-10-01', to: '2026-10-31' }))
    const h = day('2026-10-29')
    expect(h.dataset.kind).toBe('HOLIDAY')
    expect(h.querySelector('[data-slot="or-cal-day-flag"]')).not.toBeNull()
    expect(h.getAttribute('aria-label')).toContain('Cumhuriyet Bayramı')
    expect(h.getAttribute('aria-label')).toContain(TR['or.cal.holidayAria'])
    expect(h.getAttribute('title')).toBe('Cumhuriyet Bayramı')
    const list = slot('or-cal-holidays')
    expect(list.querySelectorAll('[data-slot="or-cal-holiday"]')).toHaveLength(1)
    expect(list.textContent).toContain('29.10')
    expect(list.textContent).toContain('Cumhuriyet Bayramı')
  })

  it('tatil ama rutin sürüyor: liste notu söyler, hücre iş günü durumunu korur', async () => {
    cal().mockImplementation((team, { from, to }) => Promise.resolve(calendarResponse(from, to, {
      '2026-11-10': { holiday_name: 'Deneme Günü', status: 'COMPLETED' },
    })))
    render(<Harness />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(day('2026-11-10').dataset.status).toBe('COMPLETED')
    expect(day('2026-11-10').dataset.kind).toBeUndefined()
    expect(day('2026-11-10').querySelector('[data-slot="or-cal-day-flag"]')).not.toBeNull()
    expect(slot('or-cal-holidays').textContent).toContain(TR['or.cal.holidayWorking'])
  })

  it('klavye: ok tuşları odağı gezdirir, PageUp önceki ayı okur; Enter günü açar; ay dönüşü önbellekten', async () => {
    const onSelect = vi.fn()
    render(<Harness onSelect={onSelect} />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    act(() => { day('2026-11-26').focus() })
    fireEvent.keyDown(day('2026-11-26'), { key: 'ArrowLeft' })
    await waitFor(() => expect(document.activeElement).toBe(day('2026-11-25')))
    // Gelecek günler üst sınırda kalır: bugünden ileri gidilmez
    fireEvent.keyDown(day('2026-11-25'), { key: 'ArrowDown' })
    await waitFor(() => expect(document.activeElement).toBe(day('2026-11-26')))
    fireEvent.keyDown(day('2026-11-26'), { key: 'PageUp' })
    await waitFor(() => expect(slot('or-cal').dataset.month).toBe('2026-10'))
    await waitFor(() => expect(document.activeElement).toBe(day('2026-10-26')))
    expect(cal()).toHaveBeenLastCalledWith(7, expect.objectContaining({ from: '2026-10-01', to: '2026-10-31' }))
    fireEvent.click(slot('or-cal-next'))
    await waitFor(() => expect(slot('or-cal').dataset.month).toBe('2026-11'))
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(cal()).toHaveBeenCalledTimes(2)   // Kasım önbellekten
    act(() => { day('2026-11-26').focus() })
    fireEvent.keyDown(day('2026-11-26'), { key: 'Home' })
    await waitFor(() => expect(document.activeElement).toBe(day('2026-11-23')))
    fireEvent.click(document.activeElement)
    expect(onSelect).toHaveBeenCalledWith('2026-11-23')
  })

  it('ay okları: bugünün ayından ileri gidilmez; rutinin başlangıcı sınır değil (yeniden açmada bugüne kayar)', async () => {
    // Duraklatılıp 25 Kasım'da yeniden açılan rutin: routine_since bugüne yakın, eski aylarda kayıtlı günler var
    cal().mockImplementation((team, { from, to }) => Promise.resolve(ok({
      from, to, today: TODAY, routine_since: '2026-11-25', days: monthDays(from, to),
    })))
    render(<Harness />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(slot('or-cal-next')).toBeDisabled()
    for (let i = 0; i < 3; i += 1) {
      expect(slot('or-cal-prev')).not.toBeDisabled()
      fireEvent.click(slot('or-cal-prev'))
      await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    }
    expect(slot('or-cal').dataset.month).toBe('2026-08')
    expect(day('2026-08-12').dataset.status).toBe('COMPLETED')
    expect(day('2026-08-12').className).not.toContain('opacity-45')
    expect(slot('or-cal-next')).not.toBeDisabled()
  })

  it('geri sınır: bugünün ayından ' + MAX_MONTHS_BACK + ' ay öncesine ok ve klavye gitmez', async () => {
    expect(MAX_MONTHS_BACK).toBe(24)
    render(<Harness date="2024-11-15" />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(slot('or-cal').dataset.month).toBe('2024-11')
    expect(slot('or-cal-prev')).toBeDisabled()
    act(() => { day('2024-11-15').focus() })
    fireEvent.keyDown(day('2024-11-15'), { key: 'PageUp' })
    expect(slot('or-cal').dataset.month).toBe('2024-11')
    expect(document.activeElement).toBe(day('2024-11-15'))
    act(() => { day('2024-11-01').focus() })
    fireEvent.keyDown(day('2024-11-01'), { key: 'ArrowLeft' })
    expect(slot('or-cal').dataset.month).toBe('2024-11')
    expect(cal()).toHaveBeenCalledTimes(1)
    // Bir ay ileri: geri ok yeniden açılır
    fireEvent.click(slot('or-cal-next'))
    await waitFor(() => expect(slot('or-cal').dataset.month).toBe('2024-12'))
    expect(slot('or-cal-prev')).not.toBeDisabled()
  })

  it('içinde bulunulan ayın yaklaşan tatili ve hafta sonları görünür; gelecek gün seçilemez, gezici odak taşınmaz', async () => {
    cal().mockImplementation((team, { from, to }) => Promise.resolve(calendarResponse(from, to, {
      '2026-11-27': { workday: false, non_workday_reason: 'HOLIDAY', holiday_name: 'Gelecek Bayram', status: 'NOT_WORKDAY', required: 0 },
    })))
    const onSelect = vi.fn()
    render(<Harness onSelect={onSelect} />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(day('2026-11-27').dataset.kind).toBe('HOLIDAY')
    expect(day('2026-11-27').dataset.future).toBe('true')
    expect(day('2026-11-28').dataset.kind).toBe('WEEKEND')
    expect(slot('or-cal-holidays').textContent).toContain('Gelecek Bayram')
    act(() => { day('2026-11-27').focus() })
    expect(day('2026-11-26').tabIndex).toBe(0)
    expect(day('2026-11-27').tabIndex).toBe(-1)
    fireEvent.click(day('2026-11-27'))
    expect(onSelect).not.toHaveBeenCalled()
  })

  it('ay dışı boş hücreler ağaçta kalır (gizlenmez): her satırda 7 gridcell', async () => {
    render(<Harness />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    const rows = [...document.querySelectorAll('[data-slot="or-cal-grid"] [role="row"]')].slice(1)
    expect(rows.length).toBeGreaterThanOrEqual(5)
    for (const r of rows) {
      const cells = r.querySelectorAll('[role="gridcell"]')
      expect(cells).toHaveLength(7)
      for (const c of cells) expect(c.getAttribute('aria-hidden')).toBeNull()
    }
  })

  it('okunamayan ay: hata + yeniden dene; günler yine seçilebilir', async () => {
    cal().mockReset()
    cal().mockResolvedValueOnce({ success: false, status: 500, code: 'INTERNAL_ERROR' })
      .mockImplementation((team, { from, to }) => Promise.resolve(calendarResponse(from, to)))
    const onSelect = vi.fn()
    render(<Harness onSelect={onSelect} />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('failed'))
    expect(slot('or-cal-failed').textContent).toContain(TR['or.cal.loadFailed'])
    expect(day('2026-11-20').dataset.status).toBe('UNKNOWN')
    fireEvent.click(slot('or-cal-retry'))
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(day('2026-11-20').dataset.status).toBe('COMPLETED')
    fireEvent.click(day('2026-11-20'))
    expect(onSelect).toHaveBeenCalledWith('2026-11-20')
  })

  it('geç yanıt: önceki ayın yanıtı sonradan gelirse yeni ayın üstüne yazılmaz', async () => {
    let releaseNov
    cal().mockReset()
    cal().mockImplementationOnce((team, { from, to }) => new Promise((res) => { releaseNov = () => res(calendarResponse(from, to)) }))
      .mockImplementation((team, { from, to }) => Promise.resolve(calendarResponse(from, to, {
        '2026-10-05': { status: 'MISSED' },
      })))
    render(<Harness />)
    await waitFor(() => expect(cal()).toHaveBeenCalledTimes(1))
    fireEvent.click(slot('or-cal-prev'))
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(slot('or-cal').dataset.month).toBe('2026-10')
    await act(async () => { releaseNov() })
    expect(slot('or-cal').dataset.month).toBe('2026-10')
    expect(day('2026-10-05').dataset.status).toBe('MISSED')
  })

  it('"Bugün" düğmesi bugünü açar; seçili gün bugünse kapalı', async () => {
    const onSelect = vi.fn()
    const { unmount } = render(<Harness onSelect={onSelect} />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(slot('or-cal-today')).toBeDisabled()
    unmount()
    render(<Harness date="2026-11-03" onSelect={onSelect} />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    fireEvent.click(slot('or-cal-today'))
    expect(onSelect).toHaveBeenCalledWith(TODAY)
  })

  it('yeniden açılış ayı tazeden okur (pencere kapalıyken gün tamamlanmış olabilir)', async () => {
    render(<Harness />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(day('2026-11-26').dataset.status).toBe('OPEN')
    fireEvent.click(day('2026-11-20'))
    await waitFor(() => expect(slot('h-open').textContent).toBe('false'))
    cal().mockImplementation((team, { from, to }) => Promise.resolve(calendarResponse(from, to, {
      '2026-11-26': { status: 'COMPLETED' },
    })))
    fireEvent.click(screen.getByRole('button', { name: TR['or.cal.open'] }))
    await waitFor(() => expect(cal()).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(day('2026-11-26').dataset.status).toBe('COMPLETED'))
  })

  it('başka aya gidip seçmeden kapatınca yeniden açılış eski ayı boşa okumaz', async () => {
    render(<Harness />)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    fireEvent.click(slot('or-cal-prev'))
    await waitFor(() => expect(slot('or-cal').dataset.month).toBe('2026-10'))
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(cal()).toHaveBeenCalledTimes(2)
    fireEvent.keyDown(slot('or-cal'), { key: 'Escape' })
    await waitFor(() => expect(slot('h-open').textContent).toBe('false'))
    fireEvent.click(screen.getByRole('button', { name: TR['or.cal.open'] }))
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(slot('or-cal').dataset.month).toBe('2026-11')
    expect(cal()).toHaveBeenCalledTimes(3)
    expect(cal().mock.calls[2][1]).toEqual(expect.objectContaining({ from: '2026-11-01' }))
  })

  it('tetik: kapalıyken okuma yok; tıklayınca açılır', async () => {
    render(<Harness initialOpen={false} />)
    expect(slot('or-cal')).toBeNull()
    expect(cal()).not.toHaveBeenCalled()
    const trigger = screen.getByRole('button', { name: TR['or.cal.open'] })
    expect(trigger.getAttribute('aria-keyshortcuts')).toBe('m')
    fireEvent.click(trigger)
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
  })
})
