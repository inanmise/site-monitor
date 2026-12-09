import { describe, it, expect, vi, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    teamGuides: { list: vi.fn(), save: vi.fn() },
    monitoring: { getMonitorNotes: vi.fn(), saveMonitorGuide: vi.fn() },
  }),
}))
// Tembel Markdown düzenleyicisi jsdom'da 1 sn içinde yüklenmeyebilir: yazma alanı (textareaProps aynen geçer) + görünüm taklidi
vi.mock('../components/ui/MarkdownEditor.jsx', () => ({
  default: ({ value, onChange, editable = true, textareaProps }) => (editable
    ? <textarea data-slot="md-edit" value={value || ''} onChange={(e) => onChange(e.target.value)} {...textareaProps} />
    : <div data-slot="md-view">{value}</div>),
}))
import { api } from '../api/client'
import TeamGuidesDialog from '../components/admin/teams/TeamGuidesDialog.jsx'
import MonitorNotes from '../components/MonitorNotes.jsx'
import { FAMILIES, MAX_CHARS, draftError, guideRows, isUnsupported } from '../components/admin/teams/teamGuidesModel.js'

/**
 * İ3 §13 (2026-12-03): takım × aile çalışma kılavuzu — model sunucuyla aynı (aileler, uzunluk), pencere (salt okunur,
 * düzenle → kaydet gövdesi, 409 çakışma, alan hatası, eski sunucu) ve izleme penceresindeki "devralındı" etiketi.
 */
const JAVA = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/TeamGuides.java'), 'utf8')
const LONG_TEAM = 'Altyapı Ağ ve Güvenlik Operasyonları Takımı (Bölge Müdürlüğü / İstanbul Avrupa Yakası)'

describe('teamGuidesModel — sunucu aynası', () => {
  it('aile listesi ve uzunluk sınırı TeamGuides.java ile birebir', () => {
    const list = JAVA.match(/FAMILIES = List\.of\(([\s\S]*?)\);/)[1].match(/"([a-z]+)"/g).map((s) => s.slice(1, -1))
    expect(FAMILIES).toEqual(list)
    expect(MAX_CHARS).toBe(Number(JAVA.match(/MAX_CHARS = ([\d_]+);/)[1].replace(/_/g, '')))
  })

  it('guideRows: kılavuzu olmayan aile de satır (sürüm 0); sunucunun aile sırası önceliklidir', () => {
    const rows = guideRows({ families: ['ping', 'cert'], guides: [{ family: 'cert', guide: 'Yenile', version: 3, updated_by: 'A' }] })
    expect(rows.map((r) => [r.family, r.has, r.version])).toEqual([['ping', false, 0], ['cert', true, 3]])
    expect(guideRows({}).length).toBe(FAMILIES.length)
  })

  it('draftError + isUnsupported', () => {
    expect(draftError('a')).toBeNull()
    expect(draftError('a'.repeat(MAX_CHARS + 1))).toBe('tguide.errTooLong')
    expect(isUnsupported({ status: 405 })).toBe(true)
    expect(isUnsupported({ status: 404, code: 'NOT_FOUND', error: 'No endpoint' })).toBe(true)
    expect(isUnsupported({ status: 404, error: 'Takım bulunamadı' })).toBe(false)
    expect(isUnsupported({ status: 500 })).toBe(false)
  })
})

describe('TeamGuidesDialog', () => {
  const team = { id: 7, name: LONG_TEAM }
  const DATA = {
    team_id: 7, families: FAMILIES, max_chars: MAX_CHARS, can_edit: true,
    guides: [{ family: 'ping', guide: '## Adımlar\nSunucuyu yeniden başlat', version: 2, updated_by: 'Mehmet Kaya', updated_at: '2026-12-03T08:00:00Z' }],
  }
  beforeEach(() => {
    vi.clearAllMocks()
    api.teamGuides.list.mockResolvedValue({ success: true, data: DATA })
  })

  it('her aile bir satır; var / yok rozeti; uzun takım adı başlıkta tam', async () => {
    render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="tguide-row"]').length).toBe(FAMILIES.length))
    expect(document.querySelector('[data-family="ping"]').getAttribute('data-has')).toBe('true')
    expect(document.querySelector('[data-family="cert"]').getAttribute('data-has')).toBe('false')
    expect(screen.getByText(new RegExp(LONG_TEAM.replace(/[()/]/g, '.')))).toBeInTheDocument()
  })

  it('düzenle → kaydet: okunan sürümle gönderir, sonra listeyi yeniden okur', async () => {
    api.teamGuides.save.mockResolvedValue({ success: true, changed: true, data: { family: 'ping', version: 3 } })
    render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    const row = await waitFor(() => {
      const r = document.querySelector('[data-family="ping"]'); expect(r).not.toBeNull(); return r
    })
    fireEvent.click(within(row).getByRole('button', { name: /kılavuzunu düzenle|edit the/i }))
    const editor = await within(row).findByLabelText(/ping kılavuzu|ping guide/i)
    fireEvent.change(editor, { target: { value: 'Yeni adım' } })
    fireEvent.click(within(row).getByRole('button', { name: /^(kaydet|save)$/i }))
    await waitFor(() => expect(api.teamGuides.save).toHaveBeenCalledWith(7, 'ping', 'Yeni adım', 2))
    await waitFor(() => expect(api.teamGuides.list).toHaveBeenCalledTimes(2))
  })

  it('409: çakışma bandı + kaydet kapalı; güncel metni yükle düzenleyiciye sunucunun metnini koyar', async () => {
    api.teamGuides.save.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', updated_by: 'Zeynep Ak', updated_at: '2026-12-03T09:00:00Z' })
    render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    const row = await waitFor(() => { const r = document.querySelector('[data-family="ping"]'); expect(r).not.toBeNull(); return r })
    fireEvent.click(within(row).getByRole('button', { name: /kılavuzunu düzenle|edit the/i }))
    const editor = await within(row).findByLabelText(/ping kılavuzu|ping guide/i)
    fireEvent.change(editor, { target: { value: 'Benim metnim' } })
    fireEvent.click(within(row).getByRole('button', { name: /^(kaydet|save)$/i }))
    const band = await waitFor(() => { const b = row.querySelector('[data-slot="tguide-conflict"]'); expect(b).not.toBeNull(); return b })
    expect(band.textContent).toMatch(/Zeynep Ak/)
    expect(within(row).getByRole('button', { name: /^(kaydet|save)$/i })).toBeDisabled()
    api.teamGuides.list.mockResolvedValue({ success: true, data: { ...DATA, guides: [{ ...DATA.guides[0], guide: 'Zeynep metni', version: 4 }] } })
    fireEvent.click(within(band).getByRole('button', { name: /güncel metni yükle|load latest/i }))
    await waitFor(() => expect(row.querySelector('[data-slot="tguide-conflict"]')).toBeNull())
    expect((await within(row).findByLabelText(/ping kılavuzu|ping guide/i)).value).toBe('Zeynep metni')
  })

  it('sunucu alan hatası (guide) düzenleyicinin altında', async () => {
    api.teamGuides.save.mockResolvedValue({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'guide', error: 'Kılavuz çok uzun: kısaltın' })
    render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    const row = await waitFor(() => { const r = document.querySelector('[data-family="dns"]'); expect(r).not.toBeNull(); return r })
    fireEvent.click(within(row).getByRole('button', { name: /kılavuzunu düzenle|edit the/i }))
    const editor = await within(row).findByLabelText(/dns kılavuzu|dns guide/i)
    fireEvent.change(editor, { target: { value: 'x' } })
    fireEvent.click(within(row).getByRole('button', { name: /^(kaydet|save)$/i }))
    expect(await within(row).findByText('Kılavuz çok uzun: kısaltın')).toBeInTheDocument()
    expect(editor.getAttribute('aria-invalid')).toBe('true')
  })

  it('salt okunur: düzenle düğmesi yok, bilgi bandı var; satır açınca kılavuz okunur', async () => {
    api.teamGuides.list.mockResolvedValue({ success: true, data: { ...DATA, can_edit: false } })
    render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    const row = await waitFor(() => { const r = document.querySelector('[data-family="ping"]'); expect(r).not.toBeNull(); return r })
    expect(within(row).queryByRole('button', { name: /kılavuzunu düzenle|edit the/i })).toBeNull()
    fireEvent.click(within(row).getByRole('button', { name: /ping/i, expanded: false }))
    expect(await within(row).findByText(/Sunucuyu yeniden başlat/)).toBeInTheDocument()
    expect(within(row).getByText(/Mehmet Kaya/)).toBeInTheDocument()
  })

  it('okuma hatası "okunamadı" + yeniden dene (asla boş liste değil); eski sunucu (405) "bu sürümde yok"', async () => {
    api.teamGuides.list.mockResolvedValueOnce({ success: false, status: 500, error: 'boom' })
    const { unmount } = render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    const retry = await screen.findByRole('button', { name: /yeniden dene|try again/i })
    expect(document.querySelectorAll('[data-slot="tguide-row"]').length).toBe(0)
    fireEvent.click(retry)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="tguide-row"]').length).toBe(FAMILIES.length))
    unmount()
    api.teamGuides.list.mockResolvedValueOnce({ success: false, status: 405 })
    render(<TeamGuidesDialog team={team} onClose={() => {}} />)
    expect(await screen.findByText(/sürümü takım kılavuzlarını|does not know team guides/i)).toBeInTheDocument()
  })
})

describe('MonitorNotes — takım kılavuzundan devralındı', () => {
  it('izleme rehberi yoksa team_guide "devralındı" bloğuyla gösterilir; rehber varsa gösterilmez', async () => {
    api.monitoring.getMonitorNotes.mockResolvedValueOnce({ success: true, data: { guide: null, notes: [],
      team_guide: { team_id: 7, team_name: LONG_TEAM, family: 'ping', guide: 'Takımın ping adımı', updated_by: 'M' } } })
    const { unmount } = render(<MonitorNotes type="PING" target="1.2.3.4" />)
    const block = await waitFor(() => { const b = document.querySelector('[data-slot="note-inherited-guide"]'); expect(b).not.toBeNull(); return b })
    expect(block.textContent).toMatch(/Takım kılavuzundan devralındı|Inherited from the team guide/)
    expect(block.textContent).toContain(LONG_TEAM)
    expect(await within(block).findByText(/Takımın ping adımı/)).toBeInTheDocument()
    unmount()
    api.monitoring.getMonitorNotes.mockResolvedValueOnce({ success: true, data: { guide: { guide: 'Kendi rehberi' }, notes: [],
      team_guide: { team_id: 7, team_name: 'X', family: 'ping', guide: 'Takımın' } } })
    render(<MonitorNotes type="PING" target="1.2.3.4" />)
    await waitFor(() => expect(document.querySelector('[data-slot="note-team-guide"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="note-inherited-guide"]')).toBeNull()
  })

  it('İ3 inceleme #1: pencerenin izlemesinin takımı sunucuya gider (kılavuz yalnız o takımdan)', async () => {
    api.monitoring.getMonitorNotes.mockResolvedValueOnce({ success: true, data: { guide: null, notes: [] } })
    render(<MonitorNotes type="PING" target="1.2.3.4" teamId={7} />)
    await waitFor(() => expect(api.monitoring.getMonitorNotes).toHaveBeenCalledWith('PING', '1.2.3.4', 7))
  })
})
