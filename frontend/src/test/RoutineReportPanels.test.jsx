import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, fireEvent, waitFor, screen } from './test-utils.jsx'

// Nöbet rutinleri PAKET D (2026-12-11): yönetici panosu (bilinmeyen asla yeşil, eski sunucu / yetki / hata durumları,
// geniş kap tablo dar kap kart), görev etkinliği (öneri nedenleri yalnız bilinen kodlar) ve "PDF doğrula" (özet girdisi
// istemcide denetlenir, sonuç tonu).
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    oncallRoutines: {
      manager: vi.fn(),
      taskEffectiveness: vi.fn(),
      verifyAuditFile: vi.fn(),
      verifyAuditDigest: vi.fn(),
    },
  }),
}))
const widthBox = vi.hoisted(() => ({ w: 0 }))
vi.mock('../hooks/useElementWidth.js', async (orig) => ({
  ...(await orig()),
  useElementWidth: () => [() => {}, widthBox.w],
}))

import { api } from '../api/client'
import ManagerPanel from '../components/oncallroutine/report/ManagerPanel.jsx'
import TaskEffectiveness from '../components/oncallroutine/report/TaskEffectiveness.jsx'
import VerifyAuditDialog from '../components/oncallroutine/report/VerifyAuditDialog.jsx'

const LONG = 'Bireysel Bankacılık Dijital Kanallar Operasyon ve İzleme Takımı (Genel Müdürlük / Merkez)'

function managerData(over = {}) {
  return {
    window_days: 30,
    weeks: ['2026-W47', '2026-W48'],
    summary: { teams: 2, on_time_pct: 72.5, on_time_pct_prev: 80, today: { OVERDUE: 1 }, problems_open: 3, problems_high: 1 },
    teams: [
      {
        team_id: 1, team_name: 'Mobil', responsible_name: 'Ayşe',
        today: { state: 'COMPLETED', required: 4, resolved: 4 },
        compliance: { on_time_pct: 95, settled: 20 }, on_time_pct_prev: 90,
        problems_open: { total: 0 }, trend: [{ week: '2026-W48', on_time_pct: 95, settled: 5 }],
      },
      {
        team_id: 2, team_name: LONG, responsible_name: null,
        today: { state: 'OVERDUE', required: 4, resolved: 1, overdue: 3 },
        compliance: { on_time_pct: null, settled: 0 },
        problems_open: { total: 3, HIGH: 1 }, trend: [],
      },
    ],
    ...over,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  widthBox.w = 0
})

describe('ManagerPanel', () => {
  it('satırlar en kötüden; bilinmeyen uyum gri; geç takım ilk', async () => {
    api.oncallRoutines.manager.mockResolvedValue({ success: true, data: managerData() })
    const onOpen = vi.fn()
    render(<ManagerPanel open onClose={() => {}} onOpenTeam={onOpen} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('ok'))
    const rows = [...document.querySelectorAll('[data-slot="or-mgr-row"]')]
    expect(rows.map((r) => r.dataset.team)).toEqual(['2', '1'])
    const tones = rows.map((r) => r.querySelector('[data-slot="or-mgr-ontime"]').dataset.tone)
    expect(tones[0]).not.toBe('ok')
    expect(tones[1]).toBe('ok')
    expect(screen.getByText(LONG)).toBeTruthy()
    fireEvent.click(rows[0].querySelector('[data-slot="or-mgr-team"]'))
    expect(onOpen).toHaveBeenCalledWith(2)
  })

  it('takım bu sayfada açılamazsa (onOpenTeam false) pano açık kalır; açılırsa kapanır', async () => {
    api.oncallRoutines.manager.mockResolvedValue({ success: true, data: managerData() })
    const onClose = vi.fn()
    const onOpen = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    render(<ManagerPanel open onClose={onClose} onOpenTeam={onOpen} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('ok'))
    const link = () => document.querySelector('[data-slot="or-mgr-row"] [data-slot="or-mgr-team"]')
    fireEvent.click(link())
    expect(onOpen).toHaveBeenCalledTimes(1)
    expect(onClose).not.toHaveBeenCalled()
    fireEvent.click(link())
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('arama süzer (ertelenmiş değer), eşleşme yoksa boş durum', async () => {
    api.oncallRoutines.manager.mockResolvedValue({ success: true, data: managerData() })
    render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('ok'))
    fireEvent.change(document.querySelector('[data-slot="or-mgr-search"]'), { target: { value: 'mobil' } })
    await waitFor(() => expect([...document.querySelectorAll('[data-slot="or-mgr-row"]')].map((r) => r.dataset.team)).toEqual(['1']))
    fireEvent.change(document.querySelector('[data-slot="or-mgr-search"]'), { target: { value: 'zzzz-yok' } })
    await waitFor(() => expect(document.querySelectorAll('[data-slot="or-mgr-row"]')).toHaveLength(0))
  })

  it('kaçırılan gün sayısı gelmezse "—" (NaN çizilmez)', async () => {
    api.oncallRoutines.manager.mockResolvedValue({ success: true, data: managerData() })
    render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('ok'))
    expect(document.querySelector('[data-slot="or-mgr-list"]').textContent).not.toMatch(/NaN/)
  })

  it('okunamayan parça "—", asla yeşil', async () => {
    api.oncallRoutines.manager.mockResolvedValue({ success: true, data: managerData({ compliance_unavailable: true }) })
    render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr-unavailable"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="or-mgr-tile-ontime"]').dataset.tone).toBe('unknown')
    for (const c of document.querySelectorAll('[data-slot="or-mgr-ontime"]')) expect(c.dataset.tone).toBe('unknown')
  })

  it('dar kapta kartlar', async () => {
    widthBox.w = 500
    api.oncallRoutines.manager.mockResolvedValue({ success: true, data: managerData() })
    render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="or-mgr-card"]')).toHaveLength(2))
    expect(document.querySelector('[data-slot="or-mgr-list"]').dataset.layout).toBe('cards')
  })

  it('hata, eski sunucu ve yetki durumları', async () => {
    api.oncallRoutines.manager.mockResolvedValueOnce({ success: false, status: 500 })
    const { unmount } = render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('failed'))
    unmount()
    api.oncallRoutines.manager.mockResolvedValueOnce({ success: false, status: 405 })
    const r2 = render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('unsupported'))
    r2.unmount()
    api.oncallRoutines.manager.mockResolvedValueOnce({ success: false, status: 403, code: 'ROUTINE_MANAGER_FORBIDDEN' })
    render(<ManagerPanel open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-mgr"]').dataset.state).toBe('forbidden'))
  })
})

describe('TaskEffectiveness', () => {
  it('öneri listesi yalnız bilinen nedenlerle; en çok sorun bulduranlar', async () => {
    api.oncallRoutines.taskEffectiveness.mockResolvedValue({
      success: true,
      data: {
        days: 90, tasks_seen: 3,
        review: [{ task_id: 't1', title: 'Yedek kontrolü', occurrences: 40, done: 40, skipped: 0, problems: 0, reasons: ['NO_PROBLEMS_FOUND', 'X'] }],
        top_catchers: [{ task_id: 't2', title: 'Disk alanı', problems: 4, in_template: false }],
      },
    })
    render(<TaskEffectiveness teamId={7} />)
    await waitFor(() => expect(document.querySelector('[data-slot="or-eff-review-item"]')).toBeTruthy())
    const reasons = [...document.querySelectorAll('[data-slot="or-eff-review-item"] [data-reason]')].map((b) => b.dataset.reason)
    expect(reasons).toEqual(['NO_PROBLEMS_FOUND'])
    expect(document.querySelectorAll('[data-slot="or-eff-catcher"]')).toHaveLength(1)
  })
})

describe('VerifyAuditDialog', () => {
  it('geçersiz özet sunucuya gitmez; geçerli özet DATA_MATCH nötr (dosyayı kanıtlamaz)', async () => {
    api.oncallRoutines.verifyAuditDigest.mockResolvedValue({
      success: true, data: { result: 'DATA_MATCH', report: { uid: 'ORA-20261201-ABCDEF12', from: '2026-11-01', to: '2026-11-30', data_sha256: 'ab'.repeat(32) } },
    })
    render(<VerifyAuditDialog open onClose={() => {}} />)
    fireEvent.click(screen.getByRole('button', { name: /özet|digest/i }))
    const ta = await waitFor(() => document.querySelector('[data-slot="or-verify-digest"]'))
    fireEvent.change(ta, { target: { value: 'kısa' } })
    fireEvent.click(document.querySelector('[data-slot="or-verify-run"]'))
    await waitFor(() => expect(ta.getAttribute('aria-invalid')).toBe('true'))
    expect(api.oncallRoutines.verifyAuditDigest).not.toHaveBeenCalled()
    fireEvent.change(ta, { target: { value: 'AB'.repeat(32) } })
    fireEvent.click(document.querySelector('[data-slot="or-verify-run"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="or-verify-result"]')?.dataset.result).toBe('DATA_MATCH'))
    expect(api.oncallRoutines.verifyAuditDigest).toHaveBeenCalledWith('ab'.repeat(32))
    expect(document.querySelector('[data-slot="or-verify-result"]').dataset.tone).toBe('info')
  })

  it('PDF okunamadıysa ya da sunucu meşgulse bunu söyler (sessiz NOT_FOUND değil)', async () => {
    api.oncallRoutines.verifyAuditFile.mockResolvedValue({ success: true, data: { result: 'NOT_FOUND', pdf_read: 'unreadable' } })
    render(<VerifyAuditDialog open onClose={() => {}} />)
    const input = await waitFor(() => document.querySelector('[data-slot="or-verify-file"]'))
    fireEvent.change(input, { target: { files: [new File(['%PDF-1.4'], 'r.pdf', { type: 'application/pdf' })] } })
    fireEvent.click(document.querySelector('[data-slot="or-verify-run"]'))
    const note = await waitFor(() => { const n = document.querySelector('[data-slot="or-verify-pdf-read"]'); expect(n).not.toBeNull(); return n })
    expect(note.dataset.read).toBe('unreadable')
    expect(note.textContent).not.toMatch(/or\.verify/)
  })

  it('dosya seçilmeden doğrulanmaz; değişmiş PDF kırmızı', async () => {
    api.oncallRoutines.verifyAuditFile.mockResolvedValue({ success: true, data: { result: 'CHANGED' } })
    render(<VerifyAuditDialog open onClose={() => {}} />)
    fireEvent.click(document.querySelector('[data-slot="or-verify-run"]'))
    expect(api.oncallRoutines.verifyAuditFile).not.toHaveBeenCalled()
    const input = document.querySelector('[data-slot="or-verify-file"]')
    const f = new File(['%PDF-1.7'], 'rapor.pdf', { type: 'application/pdf' })
    fireEvent.change(input, { target: { files: [f] } })
    fireEvent.click(document.querySelector('[data-slot="or-verify-run"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="or-verify-result"]')?.dataset.tone).toBe('danger'))
  })
})
