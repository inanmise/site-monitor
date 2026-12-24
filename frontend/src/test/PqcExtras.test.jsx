import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, act } from './test-utils.jsx'
import { pqcOverview, pqcSeries } from '../../e2e/support/pqcMocks.js'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * Kuantum Geçişi ek kartları (paket D2, 2026-12-11): yenileme takvimi, günlük eğilim (okunamadı / bu sürümde yok /
 * kayıt toplanıyor asla "değişmedi" demez), dışa aktarım menüsü modülü yalnız tıklamada yükler.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { series: vi.fn(), cbom: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
}))
const exportMock = vi.hoisted(() => ({ exportPqcXlsx: vi.fn(() => true), exportPqcPdf: vi.fn(async () => false),
  exportPqcPresentation: vi.fn(async () => true) }))
vi.mock('../components/pqc/pqcExport.js', () => exportMock)
import { api } from '../api/client'
import { CatalogNote, ExpiryCard, ExportMenu, TrendCard } from '../components/pqc/PqcExtras.jsx'

describe('PqcExtras', () => {
  beforeEach(() => {
    api.pqc.series.mockReset()
    exportMock.exportPqcXlsx.mockClear(); exportMock.exportPqcPdf.mockClear(); exportMock.exportPqcPresentation.mockClear()
    api.pqc.cbom.mockReset()
  })

  it('ExpiryCard: kural öncesi / sonrası / bilinmeyen ve ay çubukları; alan yoksa çizilmez; kritik yoksa boş', () => {
    const { rerender } = render(<ExpiryCard data={pqcOverview()} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-expiry-before"]')).toHaveTextContent('2')
    expect(document.querySelector('[data-slot="pqp-expiry-after"]')).toHaveTextContent('1')
    const months = [...document.querySelectorAll('[data-slot="pqp-expiry-month"]')]
    expect(months.map((m) => m.getAttribute('data-month'))).toEqual(['2027-01', '2027-02', '2027-04'])
    expect(months.map((m) => m.getAttribute('data-before'))).toEqual(['true', 'true', 'false'])
    expect(document.querySelector('[data-slot="pqp-expiry-expired"]')).toBeNull()
    rerender(<ExpiryCard data={pqcOverview({ critical_expiry: { ...pqcOverview().critical_expiry, expired: 2 } })} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-expiry-expired"]')).toHaveTextContent('2 of them have already expired')
    rerender(<ExpiryCard data={pqcOverview({ critical_expiry: undefined })} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-expiry"]')).toBeNull()
    rerender(<ExpiryCard data={pqcOverview({ levels: { CRITICAL: 0 } })} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-expiry-none"]')).not.toBeNull()
  })

  it('TrendCard: seri çizilir, değişim yönü söylenir; aralık değişince yeniden okur', async () => {
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(90) })
    render(<TrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend"]')).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.series).toHaveBeenCalledWith({ scope: 'mine', days: 90 }, expect.objectContaining({ signal: expect.anything() }))
    expect(document.querySelector('[data-slot="pqp-trend-delta"]')).toHaveAttribute('data-dir', 'down')
    expect(document.querySelector('[data-slot="pqp-trend-summary"]')).toHaveTextContent('3 critical')
    fireEvent.click(screen.getByRole('button', { name: '30 days' }))
    await waitFor(() => expect(api.pqc.series).toHaveBeenLastCalledWith({ scope: 'mine', days: 30 }, expect.anything()))
  })

  it('TrendCard: 404 = bu sürümde yok, 500 = okunamadı, tek nokta = kayıt toplanıyor (asla "değişmedi")', async () => {
    api.pqc.series.mockResolvedValue({ success: false, status: 404 })
    const { unmount } = render(<TrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend-unsupported"]')).not.toBeNull())
    unmount()
    api.pqc.series.mockResolvedValue({ success: false, status: 500 })
    const r2 = render(<TrendCard scope="all" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend-failed"]')).not.toBeNull())
    r2.unmount()
    api.pqc.series.mockRejectedValue(new TypeError('Failed to fetch'))
    const r3 = render(<TrendCard scope="all" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend-failed"]')).not.toBeNull())
    r3.unmount()
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(1) })
    render(<TrendCard scope="all" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend-collecting"]')).toHaveTextContent('11 Dec 2026'))
    expect(document.querySelector('[data-slot="pqp-trend-delta"]')).toBeNull()
  })

  it('TrendCard: geç gelen eski yanıt yenisinin üstüne yazmaz', async () => {
    let first
    api.pqc.series.mockImplementationOnce(() => new Promise((r) => { first = r }))
      .mockResolvedValueOnce({ success: true, data: pqcSeries(30) })
    const { rerender } = render(<TrendCard scope="mine" lang="en" />)
    rerender(<TrendCard scope="all" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend"]')).toHaveAttribute('data-state', 'ok'))
    await act(async () => { first({ success: false, status: 500 }) })
    expect(document.querySelector('[data-slot="pqp-trend"]')).toHaveAttribute('data-state', 'ok')
  })

  it('ExportMenu: veri yokken kapalı; Excel / PDF modülü tıklamada; indirme başlamazsa hata', async () => {
    const { rerender } = render(<ExportMenu data={null} />)
    expect(document.querySelector('[data-slot="pqp-export"]')).toBeDisabled()
    rerender(<ExportMenu data={pqcOverview()} />)
    const open = () => pressMenuTrigger(document.querySelector('[data-slot="pqp-export"]'))
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: /Excel/ }))
    await waitFor(() => expect(exportMock.exportPqcXlsx).toHaveBeenCalledTimes(1))
    const sheets = exportMock.exportPqcXlsx.mock.calls[0][0]
    expect(sheets.calendar).toHaveLength(4)
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: 'PDF' }))
    await waitFor(() => expect(exportMock.exportPqcPdf).toHaveBeenCalledTimes(1))
    expect(await screen.findByText(/export file couldn't be prepared/)).toBeInTheDocument()
  })

  it('F3 ExportMenu: yönetici sunumu modelle çağrılır; CBOM kapsamla indirilir; eski sunucu / sınır / kesik ayrı söylenir', async () => {
    render(<ExportMenu data={pqcOverview()} scope="all" />)
    const open = () => pressMenuTrigger(document.querySelector('[data-slot="pqp-export"]'))
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: /Executive presentation/ }))
    await waitFor(() => expect(exportMock.exportPqcPresentation).toHaveBeenCalledTimes(1))
    const model = exportMock.exportPqcPresentation.mock.calls[0][0]
    expect(model.critical).toBe(3)
    expect(model.cas[0].name).toBe('Kurumsal Örnek Güvenli Sunucu Sertifika Otoritesi ECC 2023 – Uzun Ad')
    expect(model.actions).toEqual(['renewCritical', 'enableKex', 'measureUnknown'])

    api.pqc.cbom.mockResolvedValueOnce({ success: true, truncated: false, certificates: 40 })
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: /CBOM/ }))
    await waitFor(() => expect(api.pqc.cbom).toHaveBeenCalledWith({ scope: 'all' }))
    expect(await screen.findByText('CBOM downloaded: 40 certificates.')).toBeInTheDocument()

    api.pqc.cbom.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: /CBOM/ }))
    expect(await screen.findByText(/does not support the CBOM export yet/)).toBeInTheDocument()

    api.pqc.cbom.mockResolvedValueOnce({ success: true, truncated: true, certificates: 4998 })
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: /CBOM/ }))
    expect(await screen.findByText(/component limit \(10,000\) was reached/)).toBeInTheDocument()

    api.pqc.cbom.mockResolvedValueOnce({ success: false, status: 429, code: 'RATE_LIMITED', error: 'CBOM export limit reached: wait.' })
    open()
    fireEvent.click(await screen.findByRole('menuitem', { name: /CBOM/ }))
    expect(await screen.findByText('CBOM export limit reached: wait.')).toBeInTheDocument()
  })

  it('F3 CatalogNote: taze → sönük künye, bayat → uyarı bandı + betik adı, alan yok → çizilmez, tazelik bilinmiyor → uyarı yok', () => {
    const { rerender, container } = render(<CatalogNote catalog={{ version: 45, retrieved: '2026-12-11', age_days: 1, stale: false }} lang="en" />)
    const n = () => container.querySelector('[data-slot="pqp-catalog"]')
    expect(n()).toHaveAttribute('data-stale', 'false')
    expect(n()).toHaveTextContent('version 45')
    rerender(<CatalogNote catalog={{ version: 45, retrieved: '2026-12-11', age_days: 120, stale: true }} lang="en" />)
    expect(n()).toHaveAttribute('data-stale', 'true')
    expect(n()).toHaveTextContent('120 days ago')
    expect(n()).toHaveTextContent('scripts/refresh-chrome-root-store.sh')
    rerender(<CatalogNote catalog={{ version: 45, retrieved: '2026-12-11' }} lang="en" />)
    expect(n()).toHaveAttribute('data-stale', 'unknown')
    rerender(<CatalogNote catalog={undefined} lang="en" />)
    expect(n()).toBeNull()
  })
})
