import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — denetim izi PDF kartı (inceleme 2026-12-24): `today` gelmediğinde varsayılan aralığın sonu İSTANBUL günüdür,
 * UTC değil (21:00–24:00 UTC arasında UTC tarihi bir gün geride kalır ve aralık bugünü kaçırırdı).
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      reportSettings: vi.fn(), saveReportSettings: vi.fn(), auditReports: vi.fn(), downloadAuditTrail: vi.fn(),
    },
  }),
}))
import { api } from '../api/client'
import RoutineReportCards from '../components/oncallroutine/report/RoutineReportCards.jsx'

const slot = (name) => document.querySelector(`[data-slot="${name}"]`)

describe('RoutineReportCards — denetim izi varsayılan aralığı', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-24T22:30:00Z'))                 // İstanbul: 25 Aralık 01:30
    api.oncallRoutines.reportSettings.mockResolvedValue({ success: true, data: { monthly_report: false } })
    api.oncallRoutines.auditReports.mockResolvedValue({ success: true, data: [] })
    api.oncallRoutines.downloadAuditTrail.mockResolvedValue({ success: true })
  })
  afterEach(() => { vi.useRealTimers(); vi.clearAllMocks() })

  it('`today` yoksa aralığın sonu İstanbul günü (25.12), başı 30 gün öncesi', async () => {
    render(<RoutineReportCards teamId={12} />)
    await waitFor(() => expect(slot('or-audit-build')).not.toBeNull())
    await waitFor(() => expect(slot('or-audit-build')).not.toBeDisabled())
    fireEvent.click(slot('or-audit-build'))
    await waitFor(() => expect(api.oncallRoutines.downloadAuditTrail).toHaveBeenCalled())
    expect(api.oncallRoutines.downloadAuditTrail).toHaveBeenCalledWith(12, { from: '2026-11-26', to: '2026-12-25' })
  })

  it('sunucunun `today` değeri verildiyse o kullanılır', async () => {
    render(<RoutineReportCards teamId={12} today="2026-12-20" />)
    await waitFor(() => expect(slot('or-audit-build')).not.toBeDisabled())
    fireEvent.click(slot('or-audit-build'))
    await waitFor(() => expect(api.oncallRoutines.downloadAuditTrail).toHaveBeenCalled())
    expect(api.oncallRoutines.downloadAuditTrail).toHaveBeenCalledWith(12, { from: '2026-11-21', to: '2026-12-20' })
  })
})
