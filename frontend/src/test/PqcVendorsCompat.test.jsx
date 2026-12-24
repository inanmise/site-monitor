import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import PqcVendorsView from '../components/pqc/vendors/PqcVendorsView.jsx'
import PqcCompatView from '../components/pqc/compat/PqcCompatView.jsx'
import PqcPage from '../components/pqc/PqcPage.jsx'

/**
 * Kuantum geçişi paket G2 — tedarikçi takibi ve eski istemci uyumluluğu ekranları: durumlar, bilinmeyenin yeşil
 * olmaması, yalnız değişen alanla kayıt, 409 çakışma bandı, mektup kopyalama, katalog arama, büyük ClientHello etkisi.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    pqc: { overview: vi.fn(), vendorList: vi.fn(), vendorSave: vi.fn(), bulkList: vi.fn(), watchList: vi.fn() },
  }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
vi.mock('../utils/copyText.js', () => ({ copyText: vi.fn(async () => true) }))
import { api } from '../api/client'
import { copyText } from '../utils/copyText.js'

const LONG_VENDOR = 'Uluslararası Ödeme Altyapı ve Bilgi Teknolojileri Danışmanlık Hizmetleri Anonim Şirketi (Bölge Müdürlüğü)'
const item = (over = {}) => ({
  inventory_id: 1, domain: 'odeme.tedarikci.example', port: 443, level: 'CRITICAL', reasons: ['CHROME_P256_CA'],
  active_issue: true, can_edit: true, team_name: 'Ödeme Sistemleri', team_id: 7, issuer_cn: 'Example CA', request: null, ...over,
})
const req = (over = {}) => ({ status: 'CONTACTED', vendor_name: LONG_VENDOR, vendor_contact: 'Ayşe <ayse@acme.example>',
  last_contact_date: '2026-12-01', expected_date: '2026-12-10', note: null, version: 3, updated_by_name: 'Ayşe Demir', ...over })
const list = (items, over = {}) => ({ success: true, data: { items, today: '2026-12-12', scope: 'mine', visible_to_all: false,
  external_total: items.length, truncated: false, ...over } })

beforeEach(() => {
  for (const f of Object.values(api.pqc)) f.mockReset?.()
  copyText.mockClear()
})

describe('PqcVendorsView', () => {
  it('liste: kutucuklar, gecikme, uzun tedarikçi adı; bilinmeyen sorun durumu "çözülmüş" sayılmaz', async () => {
    api.pqc.vendorList.mockResolvedValue(list([
      item({ request: req() }),
      item({ inventory_id: 2, domain: 'b.example', level: 'READY', active_issue: false, request: req({ status: 'DONE', vendor_name: 'B' }) }),
      item({ inventory_id: 3, domain: 'c.example', active_issue: undefined, can_edit: false }),
    ]))
    render(<PqcVendorsView />)
    expect(await screen.findByText(LONG_VENDOR)).toBeInTheDocument()
    const tile = (k) => document.querySelector(`[data-slot="pqv-tile"][data-key="${k}"]`)
    expect(tile('all')).toHaveTextContent('3')
    expect(tile('resolved')).toHaveTextContent('1')
    expect(tile('overdue')).toHaveTextContent('1')
    expect(document.querySelectorAll('[data-slot="pqv-overdue"]')).toHaveLength(1)
    // Bilinmeyen sorun durumu: "seviyesi düzelmiş" notu yok, data-active bilinmiyor.
    const rows = document.querySelectorAll('[data-slot="pqv-row"]')
    expect(rows[2].querySelector('[data-slot="pqv-level"]').getAttribute('data-active')).toBe('unknown')
    expect(rows[2].querySelector('[data-slot="pqv-resolved"]')).toBeNull()
    expect(rows[1].querySelector('[data-slot="pqv-resolved"]')).not.toBeNull()
    // Yazamayan satırda "Düzenle" yok, mektup var.
    expect(rows[2].querySelector('[data-slot="pqv-edit"]')).toBeNull()
    expect(rows[2].querySelector('[data-slot="pqv-letter"]')).not.toBeNull()
    // Kutucuk süzer.
    fireEvent.click(tile('resolved'))
    expect(document.querySelectorAll('[data-slot="pqv-row"]')).toHaveLength(1)
    expect(document.querySelector('[data-slot="pqv-count"]')).toHaveTextContent('1 / 3')
  })

  it('kesik liste: sayaç yüklenen kayıtlar içinde olduğunu söyler; sunucu sayımı yoksa kutucuk "en az" der', async () => {
    api.pqc.vendorList.mockResolvedValueOnce(list([item(), item({ inventory_id: 2, domain: 'b.example' })], { truncated: true }))
    const { unmount } = render(<PqcVendorsView />)
    await screen.findByText('b.example')
    expect(document.querySelector('[data-slot="pqv-truncated"]')).toHaveTextContent('the filter and the search work on the loaded records only')
    expect(document.querySelector('[data-slot="pqv-count"]')).toHaveTextContent('2 / 2 records (within the first 2 loaded)')
    const total = document.querySelector('[data-slot="pqv-tile"][data-key="all"] [data-at-least]')
    expect(total).toHaveTextContent('at least 2')
    unmount()
    // Sunucu sayımı varsa kutucuk kesin sayıyı yazar ("en az" yok); sayaç yine kesik olduğunu söyler
    api.pqc.vendorList.mockResolvedValueOnce(list([item()], { truncated: true,
      counts: { total: 1500, by_status: { NOT_CONTACTED: 1500 }, overdue: 0, resolved: 0, active: 1500, unknown: 0 } }))
    render(<PqcVendorsView />)
    await screen.findByText('odeme.tedarikci.example')
    expect(document.querySelector('[data-slot="pqv-tile"][data-key="all"]')).toHaveTextContent('1500')
    expect(document.querySelector('[data-at-least]')).toBeNull()
    expect(document.querySelector('[data-slot="pqv-count"]')).toHaveTextContent('within the first 1 loaded')
  })

  it('okunamayan liste "kayıt yok" değil; eski sunucu "bu sürümde yok"; boş liste yol gösterir', async () => {
    api.pqc.vendorList.mockResolvedValueOnce({ success: false, status: 500, error: 'x' })
    const { unmount } = render(<PqcVendorsView />)
    expect(await screen.findByText('The vendor follow-up list could not be read')).toBeInTheDocument()
    api.pqc.vendorList.mockResolvedValueOnce(list([]))
    fireEvent.click(document.querySelector('[data-slot="pqv-retry"]'))
    expect(await screen.findByText('No external-vendor record to follow up')).toBeInTheDocument()
    unmount()
    api.pqc.vendorList.mockResolvedValue({ success: false, status: 405 })
    render(<PqcVendorsView />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqv-unsupported"]')).not.toBeNull())
  })

  it('düzenleme yalnız değişen alanı + sürümü gönderir; değişiklik yoksa istek yok', async () => {
    api.pqc.vendorList.mockResolvedValue(list([item({ request: req() })]))
    api.pqc.vendorSave.mockResolvedValue({ success: true, data: {} })
    render(<PqcVendorsView />)
    fireEvent.click(await screen.findByRole('button', { name: 'Edit the request for odeme.tedarikci.example' }))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByText('Save'))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.pqc.vendorSave).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: 'Edit the request for odeme.tedarikci.example' }))
    const dlg2 = await screen.findByRole('dialog')
    fireEvent.change(within(dlg2).getByLabelText('Status'), { target: { value: 'PLANNED' } })
    fireEvent.click(within(dlg2).getByText('Save'))
    await waitFor(() => expect(api.pqc.vendorSave).toHaveBeenCalledWith(1, { status: 'PLANNED', version: 3 }))
  })

  it('istemci alan kuralı alanın altında; 409 çakışma bandı kimin değiştirdiğini söyler', async () => {
    api.pqc.vendorList.mockResolvedValue(list([item({ request: req() })]))
    api.pqc.vendorSave.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', updated_by: 'Mehmet Yılmaz' })
    render(<PqcVendorsView />)
    fireEvent.click(await screen.findByRole('button', { name: 'Edit the request for odeme.tedarikci.example' }))
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(within(dlg).getByLabelText('Last contact day'), { target: { value: '2026-12-20' } })
    fireEvent.click(within(dlg).getByText('Save'))
    expect(await within(dlg).findByText(/cannot be after today/)).toBeInTheDocument()
    expect(api.pqc.vendorSave).not.toHaveBeenCalled()
    fireEvent.change(within(dlg).getByLabelText('Last contact day'), { target: { value: '2026-12-11' } })
    fireEvent.click(within(dlg).getByText('Save'))
    const band = await within(dlg).findByRole('alert')
    expect(band).toHaveTextContent('Mehmet Yılmaz changed this request')
    expect(dlg.querySelector('[data-slot="pqv-save"]')).toBeDisabled()
    fireEvent.click(dlg.querySelector('[data-slot="pqv-conflict-load"]'))
    await waitFor(() => expect(api.pqc.vendorList).toHaveBeenCalledTimes(2))
  })

  it('kayıt yanıtsız kalırsa (ağ hatası / 504) "kaydedilemedi" denmez: pencere kapanır, liste yeniden okunur', async () => {
    api.pqc.vendorList.mockResolvedValue(list([item({ request: req() })]))
    api.pqc.vendorSave.mockRejectedValueOnce(new Error('Failed to fetch'))
    render(<PqcVendorsView />)
    fireEvent.click(await screen.findByRole('button', { name: 'Edit the request for odeme.tedarikci.example' }))
    let dlg = await screen.findByRole('dialog')
    fireEvent.change(within(dlg).getByLabelText('Status'), { target: { value: 'PLANNED' } })
    fireEvent.click(within(dlg).getByText('Save'))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(await screen.findByText(/did not answer for the request for odeme\.tedarikci\.example; it may have been saved/)).toBeInTheDocument()
    expect(screen.queryByText(/could not be saved/)).toBeNull()
    await waitFor(() => expect(api.pqc.vendorList).toHaveBeenCalledTimes(2))

    // 504 ağ geçidi yanıtı da belirsizdir
    api.pqc.vendorSave.mockResolvedValueOnce({ success: false, status: 504, error: 'Gateway Timeout' })
    fireEvent.click(screen.getByRole('button', { name: 'Edit the request for odeme.tedarikci.example' }))
    dlg = await screen.findByRole('dialog')
    fireEvent.change(within(dlg).getByLabelText('Status'), { target: { value: 'DONE' } })
    fireEvent.click(within(dlg).getByText('Save'))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await waitFor(() => expect(api.pqc.vendorList).toHaveBeenCalledTimes(3))

    // Kesin ret (400, alan dışı) pencereyi açık tutar ve sunucu metnini gösterir
    api.pqc.vendorSave.mockResolvedValueOnce({ success: false, status: 400, error: 'Kayıt dış taraf değil; talep açılamaz.' })
    fireEvent.click(screen.getByRole('button', { name: 'Edit the request for odeme.tedarikci.example' }))
    dlg = await screen.findByRole('dialog')
    fireEvent.change(within(dlg).getByLabelText('Status'), { target: { value: 'RESPONDED' } })
    fireEvent.click(within(dlg).getByText('Save'))
    expect(await screen.findByText('Kayıt dış taraf değil; talep açılamaz.')).toBeInTheDocument()
    expect(screen.getByRole('dialog')).toBeInTheDocument()
    expect(api.pqc.vendorList).toHaveBeenCalledTimes(3)
  })

  it('uzun liste sayfalanır (25 satır); kutucuk sayımları tüm liste üzerinden, süzgeç değişince sayfa 1', async () => {
    const many = Array.from({ length: 60 }, (_, i) => item({ inventory_id: i + 1, domain: `host-${String(i + 1).padStart(2, '0')}.example`,
      request: i % 2 === 0 ? req({ status: 'PLANNED', vendor_name: `V${i}` }) : null }))
    api.pqc.vendorList.mockResolvedValue(list(many))
    render(<PqcVendorsView />)
    await screen.findByText('host-01.example')
    expect(document.querySelectorAll('[data-slot="pqv-row"]')).toHaveLength(25)
    expect(document.querySelector('[data-slot="pqv-tile"][data-key="all"]')).toHaveTextContent('60')
    expect(document.querySelector('[data-slot="pqv-count"]')).toHaveTextContent('60 / 60')
    fireEvent.click(screen.getByRole('button', { name: 'Next' }))
    await waitFor(() => expect(screen.getByText('host-26.example')).toBeInTheDocument())
    expect(screen.queryByText('host-01.example')).toBeNull()
    // Süzgeç değişince ilk sayfaya döner
    fireEvent.click(document.querySelector('[data-slot="pqv-tile"][data-key="PLANNED"]'))
    await waitFor(() => expect(screen.getByText('host-01.example')).toBeInTheDocument())
    expect(document.querySelectorAll('[data-slot="pqv-row"]')).toHaveLength(25)
    expect(document.querySelector('[data-slot="pqv-count"]')).toHaveTextContent('30 / 60')
  })

  it('mektup: TR / EN, kopyala, mailto; adres yoksa not', async () => {
    api.pqc.vendorList.mockResolvedValue(list([item({ request: req() }), item({ inventory_id: 2, domain: 'b.example' })]))
    render(<PqcVendorsView />)
    fireEvent.click(await screen.findByRole('button', { name: 'Request letter for odeme.tedarikci.example' }))
    const dlg = await screen.findByRole('dialog')
    const text = () => dlg.querySelector('[data-slot="pqv-letter-text"]').value
    expect(text()).toContain('Quantum transition: certificate / TLS update request for odeme.tedarikci.example')
    expect(text()).toContain(`Dear ${LONG_VENDOR} team,`)
    fireEvent.click(within(dlg).getByRole('button', { name: 'Türkçe' }))
    expect(text()).toContain('Kuantum geçişine hazırlık seviyesi: Kritik.')
    expect(dlg.querySelector('[data-slot="pqv-mailto"]').getAttribute('href')).toMatch(/^mailto:ayse%40acme\.example\?subject=/)
    fireEvent.click(dlg.querySelector('[data-slot="pqv-copy"]'))
    await waitFor(() => expect(copyText).toHaveBeenCalledWith(expect.stringContaining('Kuantum geçişi:')))
    fireEvent.click(within(dlg).getByText('Close'))
    fireEvent.click(screen.getByRole('button', { name: 'Request letter for b.example' }))
    const dlg2 = await screen.findByRole('dialog')
    expect(dlg2.querySelector('[data-slot="pqv-mailto"]')).toBeNull()
    expect(dlg2.querySelector('[data-slot="pqv-no-email"]')).not.toBeNull()
  })
})

describe('PqcCompatView', () => {
  it('büyük ClientHello etkisi: düşen yollar listelenir; ölçülmemiş varken "sorun yok" kesin söylenmez', async () => {
    api.pqc.overview.mockResolvedValueOnce({ success: true, data: { hello_compat: { ok: 4, failed: 2, unknown: 1, not_asked: 0,
      failed_domains: [{ domain: 'a.example', port: 443, team_name: 'Ödeme', level: 'RISK' }, { domain: 'b.example', port: 8443 }], failed_more: 0 } } })
    const { unmount } = render(<PqcCompatView />)
    expect(await screen.findByText(/in front of 2 records drops the large ClientHello/)).toBeInTheDocument()
    expect(document.querySelectorAll('[data-slot="pqcc-impact-domain"]')).toHaveLength(2)
    expect(screen.getByText('b.example:8443')).toBeInTheDocument()
    unmount()
    api.pqc.overview.mockResolvedValueOnce({ success: true, data: { hello_compat: { ok: 4, failed: 0, unknown: 3, not_asked: 0, failed_domains: [] } } })
    render(<PqcCompatView />)
    expect(await screen.findByText(/3 records are not measured yet/)).toBeInTheDocument()
  })

  it('özet okunamazsa hata + yeniden dene; eski sunucu alanı göndermezse "bu sürüm göndermiyor"', async () => {
    api.pqc.overview.mockResolvedValueOnce({ success: false, status: 500 })
    const { unmount } = render(<PqcCompatView />)
    expect(await screen.findByText(/The inventory summary could not be read/)).toBeInTheDocument()
    unmount()
    api.pqc.overview.mockResolvedValueOnce({ success: true, data: { total: 3 } })
    render(<PqcCompatView />)
    expect(await screen.findByText('This server version does not send the large ClientHello summary.')).toBeInTheDocument()
  })

  it('katalog: derlenme günü, arama ve kategori süzgeci', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: { hello_compat: { ok: 0, failed: 0, unknown: 0, not_asked: 0, failed_domains: [] } } })
    render(<PqcCompatView />)
    expect(document.querySelector('[data-slot="pqcc-compiled"]')).toHaveTextContent('Compiled on')
    const before = document.querySelectorAll('[data-slot="pqcc-row"]').length
    expect(before).toBeGreaterThanOrEqual(10)
    fireEvent.change(document.querySelector('[data-slot="pqcc-search"]'), { target: { value: 'firewall' } })
    const after = document.querySelectorAll('[data-slot="pqcc-row"]').length
    expect(after).toBeGreaterThan(0)
    expect(after).toBeLessThan(before)
    fireEvent.change(document.querySelector('[data-slot="pqcc-search"]'), { target: { value: 'zzzz-yok' } })
    expect(screen.getByText('No client family matches the search')).toBeInTheDocument()
  })
})

describe('PqcPage — yeni görünümler', () => {
  it('pqp_view=vendors ve compat açılır', async () => {
    api.pqc.vendorList.mockResolvedValue(list([]))
    api.pqc.overview.mockResolvedValue({ success: true, data: { hello_compat: { ok: 0, failed: 0, unknown: 0, not_asked: 0, failed_domains: [] } } })
    window.history.replaceState(null, '', '/?tab=quantum&pqp_view=vendors')
    const { unmount } = render(<PqcPage />)
    expect(await screen.findByText('Vendor follow-up', { selector: 'h1' })).toBeInTheDocument()
    unmount()
    window.history.replaceState(null, '', '/?tab=quantum&pqp_view=compat')
    render(<PqcPage />)
    expect(await screen.findByText('Legacy client compatibility', { selector: 'h1' })).toBeInTheDocument()
    window.history.replaceState(null, '', '/')
  })
})
