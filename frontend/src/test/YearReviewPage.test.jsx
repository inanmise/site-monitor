import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * Yıl Özeti sayfası (YearReviewPage, 2026-12-31). Pinlenenler:
 *  - okuma durumları: yükleniyor iskeleti; 403 yetki yok (yeniden dene yok); eski sunucu (kodsuz 404 / 405) "bu sürümde yok";
 *    503 YEAR_REVIEW_BUSY "hesaplanıyor" + yeniden dene; 404 YEAR_REVIEW_NOT_FOUND; yıl yok;
 *  - okunamayan bölüm "okunamadı" kartı + ana rakam bilinmiyor (asla 0); metinler okunamadı;
 *  - yönetici menüsü ve .eml yalnız düzenleyebilen yöneticiye;
 *  - test e-postası sonuçları (gönderildi, adres yok, sınır), .eml indirilemedi, yeniden hesapla onayı, davet düğmesi.
 * Fixture'lar sahte (`e2e/support/yearReviewMocks.js`); gerçek kişi verisi yok.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    yearReview: {
      years: vi.fn(), get: vi.fn(), texts: vi.fn(), saveTexts: vi.fn(), recompute: vi.fn(), testMail: vi.fn(), downloadEml: vi.fn(),
    },
  }),
}))
vi.mock('../components/IssueReportModal.jsx', () => ({
  default: ({ onClose }) => (
    <div data-slot="fake-issue-modal"><button type="button" onClick={onClose}>close-issue</button></div>
  ),
}))

import { api } from '../api/client'
import YearReviewPage from '../components/yearreview/YearReviewPage.jsx'
import { EN } from '../i18n/en.js'
import { yrData, yrYears } from '../../e2e/support/yearReviewMocks.js'

const tEN = (k, ...a) => String(EN[k] ?? k).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const ok = (data) => ({ success: true, data })
const fail = (status, code, extra = {}) => ({ success: false, status, code, error: extra.error || `x-${status}`, ...extra })
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)
const all = (s) => [...document.querySelectorAll(`[data-slot="${s}"]`)]

async function openMenu(triggerSlot) {
  pressMenuTrigger(slot(triggerSlot))
  return screen.findByRole('menu')
}

beforeEach(() => {
  vi.clearAllMocks()
  for (const f of Object.values(api.yearReview)) f.mockReset()
  api.yearReview.years.mockResolvedValue(ok(yrYears()))
  api.yearReview.get.mockResolvedValue(ok(yrData()))
  window.history.replaceState(null, '', '/?tab=yearreview')
})
afterEach(() => { window.history.replaceState(null, '', '/') })

describe('YearReviewPage — okuma durumları', () => {
  it('önce iskelet, sonra içerik: dört grup, ana rakamlar, kaynak satırı', async () => {
    let release
    api.yearReview.get.mockReturnValue(new Promise((r) => { release = r }))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-loading')).toBeTruthy())
    release(ok(yrData()))
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-content').dataset.year).toBe('2026')
    expect(all('yr-group').map((g) => g.dataset.key)).toEqual(['usage', 'monitoring', 'processes', 'product'])
    const keys = all('yr-key')
    expect(keys.length).toBe(6)
    expect(keys.every((k) => k.dataset.known === 'true')).toBe(true)
    expect(slot('yr-source').dataset.source).toBe('live')
    expect(slot('yr-intro').textContent.length).toBeGreaterThan(5)
    expect(api.yearReview.get).toHaveBeenCalledWith(2026, expect.objectContaining({ lang: 'en' }), expect.anything())
  })

  it('403: yetki yok, yeniden dene düğmesi yok', async () => {
    api.yearReview.years.mockResolvedValue(fail(403, 'FORBIDDEN'))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-years-problem')?.dataset.kind).toBe('forbidden'))
    expect(slot('yr-retry')).toBeNull()
    expect(api.yearReview.get).not.toHaveBeenCalled()
  })

  it('eski sunucu (kodsuz 404) "bu sürümde yok"', async () => {
    api.yearReview.years.mockResolvedValue({ success: false, status: 404 })
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-years-problem')?.dataset.kind).toBe('unsupported'))
    expect(screen.getByText(tEN('yr.unsupported'))).toBeTruthy()
  })

  it('405 de "bu sürümde yok"', async () => {
    api.yearReview.years.mockResolvedValue({ success: false, status: 405 })
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-years-problem')?.dataset.kind).toBe('unsupported'))
  })

  it('503 YEAR_REVIEW_BUSY: hesaplanıyor + yeniden dene yeniden okur', async () => {
    api.yearReview.get.mockResolvedValueOnce(fail(503, 'YEAR_REVIEW_BUSY', { retry_after_seconds: 5 }))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-problem')?.dataset.kind).toBe('busy'))
    fireEvent.click(slot('yr-retry'))
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(api.yearReview.get).toHaveBeenCalledTimes(2)
  })

  it('404 YEAR_REVIEW_NOT_FOUND: yıl bulunamadı', async () => {
    api.yearReview.get.mockResolvedValue(fail(404, 'YEAR_REVIEW_NOT_FOUND'))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-problem')?.dataset.kind).toBe('notFound'))
  })

  it('okuma hatası: okunamadı + yeniden dene (asla boş özet)', async () => {
    api.yearReview.get.mockResolvedValue(fail(500, 'INTERNAL'))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-problem')?.dataset.kind).toBe('failed'))
    expect(slot('yr-retry')).toBeTruthy()
    expect(slot('yr-content')).toBeNull()
  })

  it('henüz yıl yok', async () => {
    api.yearReview.years.mockResolvedValue(ok(yrYears({ years: [] })))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-no-years')).toBeTruthy())
    expect(api.yearReview.get).not.toHaveBeenCalled()
  })

  it('okunamayan bölüm "okunamadı" kartı; ilgili ana rakam bilinmiyor, 0 değil', async () => {
    api.yearReview.get.mockResolvedValue(ok(yrData({ sections: { alarms: { state: 'unreadable', error: 'DataAccessException' } } })))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    const sec = document.querySelector('[data-slot="yr-section"][data-key="alarms"]')
    expect(sec.dataset.state).toBe('unreadable')
    expect(sec.textContent).toContain(tEN('yr.state.unreadableTitle'))
    const key = document.querySelector('[data-slot="yr-key"][data-key="alarms"]')
    expect(key.dataset.known).toBe('false')
    expect(key.textContent).toContain('—')
    expect(key.textContent).not.toMatch(/(^|\D)0(\D|$)/)
  })

  it('metinler okunamadı: giriş ve davet "okunamadı"', async () => {
    api.yearReview.get.mockResolvedValue(ok({ ...yrData(), texts: null, texts_error: 'DataAccessException' }))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-intro-unavailable')).toBeTruthy()
    expect(slot('yr-intro')).toBeNull()
    expect(slot('yr-invite-text-unavailable')).toBeTruthy()
  })

  it('dondurulmuş yıl: kaynak "anlık görüntü"', async () => {
    api.yearReview.years.mockResolvedValue(ok(yrYears({
      years: [{ year: 2026, state: 'frozen', computed_at: '2027-01-01T03:40:00Z' }], current_year: 2027,
    })))
    api.yearReview.get.mockResolvedValue(ok(yrData({ live: false, source: 'snapshot', frozen_at: '2027-01-01T03:40:00Z' })))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-source').dataset.source).toBe('snapshot')
    expect(slot('yr-year-state').dataset.state).toBe('frozen')
  })
})

describe('YearReviewPage — menüler ve eylemler', () => {
  it('düzenleyemeyen yönetici: yönetim menüsü yok, .eml yok; PDF ve afiş var', async () => {
    api.yearReview.years.mockResolvedValue(ok(yrYears({ can_edit: false })))
    api.yearReview.get.mockResolvedValue(ok(yrData({ can_edit: false, can_recompute: false })))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-admin')).toBeNull()
    const menu = await openMenu('yr-export')
    expect(menu.querySelector('[data-format="pdf"]')).toBeTruthy()
    expect(menu.querySelector('[data-format="png"]')).toBeTruthy()
    expect(menu.querySelector('[data-format="eml"]')).toBeNull()
  })

  it('düzenleyebilen yönetici: .eml ve yönetim menüsü (metin, test, yeniden hesapla)', async () => {
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    const menu = await openMenu('yr-export')
    expect(menu.querySelector('[data-format="eml"]')).toBeTruthy()
    fireEvent.keyDown(menu, { key: 'Escape' })
    await waitFor(() => expect(screen.queryByRole('menu')).toBeNull())
    const admin = await openMenu('yr-admin')
    expect(['texts', 'test-mail', 'recompute'].every((a) => admin.querySelector(`[data-action="${a}"]`))).toBe(true)
  })

  it('test e-postası gönderildi: adres iletide', async () => {
    api.yearReview.testMail.mockResolvedValue(ok({ result: 'sent', to: 'kisi@example.com' }))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    const admin = await openMenu('yr-admin')
    fireEvent.click(admin.querySelector('[data-action="test-mail"]'))
    expect(await screen.findByText(tEN('yr.mail.sent', 'kisi@example.com'))).toBeTruthy()
    expect(api.yearReview.testMail).toHaveBeenCalledWith(2026, 'en')
  })

  it('test e-postası: hesapta adres yok (409 NO_EMAIL)', async () => {
    api.yearReview.testMail.mockResolvedValue(fail(409, 'NO_EMAIL'))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await openMenu('yr-admin')).querySelector('[data-action="test-mail"]'))
    expect(await screen.findByText(tEN('yr.mail.noEmail'))).toBeTruthy()
  })

  it('test e-postası: sınır (429) bekleme süresini söyler', async () => {
    api.yearReview.testMail.mockResolvedValue(fail(429, 'RATE_LIMITED', { retry_after_seconds: 42 }))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await openMenu('yr-admin')).querySelector('[data-action="test-mail"]'))
    expect(await screen.findByText(tEN('yr.mail.rateLimited', 42))).toBeTruthy()
  })

  it('.eml indirilemedi: "indirme başlamadı" iletisi', async () => {
    api.yearReview.downloadEml.mockResolvedValue({ success: false, code: 'DOWNLOAD_FAILED' })
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await openMenu('yr-export')).querySelector('[data-format="eml"]'))
    expect(await screen.findByText(tEN('yr.export.notStarted'))).toBeTruthy()
    expect(api.yearReview.downloadEml).toHaveBeenCalledWith(2026, 'en')
  })

  it('.eml eski sunucuda (405) "bu sürümde yok"', async () => {
    api.yearReview.downloadEml.mockResolvedValue({ success: false, status: 405 })
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await openMenu('yr-export')).querySelector('[data-format="eml"]'))
    expect(await screen.findByText(tEN('yr.unsupported'))).toBeTruthy()
  })

  it('yeniden hesapla: onaydan sonra çağrılır, yeni görünüm ve ileti', async () => {
    api.yearReview.recompute.mockResolvedValue(ok(yrData({ computed_at: '2026-12-31T11:00:00Z' })))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await openMenu('yr-admin')).querySelector('[data-action="recompute"]'))
    const dialog = await screen.findByRole('dialog')
    expect(dialog.textContent).toContain(tEN('yr.recompute.title', 2026))
    expect(api.yearReview.recompute).not.toHaveBeenCalled()
    const confirm = [...dialog.querySelectorAll('button')].find((b) => b.textContent.trim() === tEN('yr.recompute.confirm'))
    fireEvent.click(confirm)
    expect(await screen.findByText(tEN('yr.recompute.done'))).toBeTruthy()
    expect(api.yearReview.recompute).toHaveBeenCalledWith(2026, 'en')
  })

  it('davet kartı "Sorun bildir" penceresini açar', async () => {
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-invite').textContent).toContain(tEN('yr.invite.title', 2027))
    fireEvent.click(slot('yr-invite-open'))
    await waitFor(() => expect(slot('fake-issue-modal')).toBeTruthy())
    fireEvent.click(screen.getByText('close-issue'))
    await waitFor(() => expect(slot('fake-issue-modal')).toBeNull())
  })

  it('yenileme hatası mevcut rakamları korur', async () => {
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    api.yearReview.get.mockResolvedValue(fail(500, 'INTERNAL', { error: 'yenileme-bozuk' }))
    fireEvent.click(slot('yr-refresh'))
    expect(await screen.findByText('yenileme-bozuk')).toBeTruthy()
    expect(slot('yr-content')).toBeTruthy()
    expect(api.yearReview.get).toHaveBeenLastCalledWith(2026, expect.objectContaining({ fresh: true }), expect.anything())
  })
})

describe('YearReviewPage — dondurulmuş yıl, ad, bilinmeyen değerler (inceleme düzeltmeleri)', () => {
  const frozen = (over = {}) => yrData({ live: false, source: 'snapshot', frozen_at: '2027-01-01T03:40:00Z', ...over })

  async function confirmRecompute() {
    fireEvent.click((await openMenu('yr-admin')).querySelector('[data-action="recompute"]'))
    const dialog = await screen.findByRole('dialog')
    const confirm = [...dialog.querySelectorAll('button')].find((b) => b.textContent.trim() === tEN('yr.recompute.confirm'))
    return { dialog, confirm }
  }

  it('dondurulmuş yılda onay metni "yalnız okunamayan bölümler" der (B1)', async () => {
    api.yearReview.get.mockResolvedValue(ok(frozen()))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    const { dialog } = await confirmRecompute()
    expect(dialog.textContent).toContain(tEN('yr.recompute.bodyFrozen'))
  })

  it('yenilenen bölümler iletide adlarıyla; hiçbiri değişmediyse "özet aynı kaldı" (B1)', async () => {
    api.yearReview.get.mockResolvedValue(ok(frozen()))
    api.yearReview.recompute.mockResolvedValue(ok({ ...frozen({ recomputed: true }), refreshed_sections: ['usage', 'notifications'] }))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await confirmRecompute()).confirm)
    expect(await screen.findByText(tEN('yr.recompute.refreshed', 'Usage, Notifications'))).toBeTruthy()
    await waitFor(() => expect(slot('yr-source').dataset.recomputed).toBe('true'))

    api.yearReview.recompute.mockResolvedValue(ok({ ...frozen(), refreshed_sections: [] }))
    fireEvent.click((await confirmRecompute()).confirm)
    expect(await screen.findByText(tEN('yr.recompute.unchanged'))).toBeTruthy()
  })

  it('409 YEAR_REVIEW_FROZEN: bilgi iletisi, hata değil; görünüm korunur (B1)', async () => {
    api.yearReview.get.mockResolvedValue(ok(frozen()))
    api.yearReview.recompute.mockResolvedValue(fail(409, 'YEAR_REVIEW_FROZEN', { error: 'donmus-yil-metni' }))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    fireEvent.click((await confirmRecompute()).confirm)
    expect(await screen.findByText('donmus-yil-metni')).toBeTruthy()
    expect(slot('yr-content')).toBeTruthy()
  })

  it('kaynak satırı: ad yalnız sunucu gönderdiyse ekranda (B3)', async () => {
    api.yearReview.get.mockResolvedValue(ok(frozen({ frozen_by_name: 'Ornek Yonetici' })))
    render(<YearReviewPage globalAdmin />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-source').textContent).toContain('Ornek Yonetici')
  })

  it('kaynak satırı: ad gelmezse yalnız tarih (B3)', async () => {
    api.yearReview.get.mockResolvedValue(ok(frozen()))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-source').textContent).toMatch(/^Frozen:/)
    expect(slot('yr-source').textContent).not.toContain('·')
  })

  it('oranı bilinmeyen takım satırı çubuk çizmez (F4)', async () => {
    const data = yrData()
    data.sections.usage.teams = [
      { team: 'Takim A', members: 10, active: 8, pct: 80 },
      { team: 'Takim B', members: 4, active: null, pct: null },
    ]
    api.yearReview.get.mockResolvedValue(ok(data))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    const rows = all('yr-team-adoption-row')
    expect(rows.length).toBe(2)
    expect(rows[0].dataset.unknown).toBeUndefined()
    expect(rows[0].querySelector('svg')).toBeTruthy()
    expect(rows[1].dataset.unknown).toBe('true')
    expect(rows[1].querySelector('svg')).toBeNull()
  })

  it('izleme günleri UTC ise not gösterilir (B8)', async () => {
    const data = yrData()
    data.sections.monitoring.utc_days = true
    api.yearReview.get.mockResolvedValue(ok(data))
    render(<YearReviewPage />)
    await waitFor(() => expect(slot('yr-content')).toBeTruthy())
    expect(slot('yr-mon-utc').textContent).toContain(tEN('yr.mon.utcDays'))
  })
})
