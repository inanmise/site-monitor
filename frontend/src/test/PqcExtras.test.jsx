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
  api: withApiFallback({ pqc: { series: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
}))
const exportMock = vi.hoisted(() => ({ exportPqcXlsx: vi.fn(() => true), exportPqcPdf: vi.fn(async () => false) }))
vi.mock('../components/pqc/pqcExport.js', () => exportMock)
import { api } from '../api/client'
import { ExpiryCard, ExportMenu, TrendCard } from '../components/pqc/PqcExtras.jsx'

describe('PqcExtras', () => {
  beforeEach(() => {
    api.pqc.series.mockReset()
    exportMock.exportPqcXlsx.mockClear(); exportMock.exportPqcPdf.mockClear()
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
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend-collecting"]')).toHaveTextContent('2026-12-11'))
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
})
