import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — SORUN YÖNETİMİ (paket B, 2026-12-11). Pinlenenler:
 *  - saf kurallar: SLA görünümü (nötr / dikkat / tehlike; bilinmeyen → null), tekrar metni, bağ hedefi (izleme sekmesi, SSL →
 *    Sertifika Panosu kartı, alarm → Alarm Geçmişi; gizli / silinmiş → gezinme YOK), arama metni kuralı, PUT gövdesi;
 *  - kart: alan yoksa bugünkü kart (rozet / not / çip yok); `sla` rozeti; tekrar notu ve içinde olay kaydı düğmesi (alttaki
 *    düğme yinelenmez); görünür bağ tek tıkla gider, gizli bağ ad / kimlik GÖSTERMEZ;
 *  - seçici: yazma beklenir (debounce), 2 karakterden az istek gitmez, sonuç seçilince PUT, 409 güncel hâli uygular, alan
 *    hatası pencerede kalır, bağ kaldırma `link: null`.
 */
vi.mock('../components/incidenthistory/IncidentFormModal.jsx', () => ({ default: () => null }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: {}, loaded: true, scope: null, canView: () => true, canEdit: () => true, canExecute: () => false, refresh: () => {},
  }),
  PermissionsProvider: ({ children }) => children,
}))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      updateProblem: vi.fn(), deleteProblem: vi.fn(), linkIncident: vi.fn(), linkProblem: vi.fn(), linkSearch: vi.fn(),
      markSeen: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
    incidents: { create: vi.fn(), options: vi.fn() },
    admin: { getTeams: vi.fn() },
  }),
}))
import { api } from '../api/client'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import ProblemCard from '../components/oncallroutine/ProblemCard.jsx'
import {
  LINK_MONITOR_TYPES, linkBody, linkState, linkTarget, recurringText, searchQuery, slaText, slaView,
} from '../components/oncallroutine/problemMgmtModel.js'
import { readJavaMain } from './helpers/javaTable.js'

const or = () => api.oncallRoutines
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const slots = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]
const fakeT = (k, ...a) => `${k}|${a.join(',')}`

function problem(extra = {}) {
  return {
    id: 55, status: 'OPEN', severity: 'HIGH', note: 'Kuyruk birikiyor', resolution_note: null, task_id: 't-a',
    task_title: 'Altyapı panolarını kontrol et', section_title: 'Gün başlangıcı', day: '2026-11-24', age_days: 2,
    created_by_name: 'Ayşe Yılmaz', created_at: '2026-11-24T06:42:00Z', incident: null, images: [], version: 3,
    can_edit: true, can_delete: false, ...extra,
  }
}

let navEvents = []
const onNav = (e) => navEvents.push(e.detail)
beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  navEvents = []
  window.addEventListener('sm:navigate', onNav)
  api.incidents.options.mockResolvedValue({ success: true, data: [] })
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
})
afterEach(() => { window.removeEventListener('sm:navigate', onNav); vi.useRealTimers() })

describe('saf kurallar', () => {
  const now = Date.parse('2026-11-26T12:00:00Z')

  it('slaView: durum → ton; süre içinde kalan, dolunca geçen; bozuk / bilinmeyen alan → null', () => {
    const ok = slaView({ state: 'ok', hours: 4, due_at: '2026-11-26T13:30:00Z', escalate_at: '2026-11-26T17:30:00Z' }, now)
    expect(ok).toMatchObject({ state: 'ok', tone: 'neutral', hours: 4, leftMs: 90 * 60000 })
    const over = slaView({ state: 'overdue', hours: 4, due_at: '2026-11-26T10:00:00Z', escalate_at: '2026-11-26T14:00:00Z' }, now)
    expect(over).toMatchObject({ tone: 'warning', overMs: 2 * 3600000 })
    expect(slaView({ state: 'escalated', hours: 4, due_at: '2026-11-26T06:00:00Z' }, now).tone).toBe('destructive')
    expect(slaView(null, now)).toBeNull()
    expect(slaView({ state: 'weird', hours: 4, due_at: '2026-11-26T06:00:00Z' }, now)).toBeNull()
    expect(slaView({ state: 'ok', hours: 4, due_at: 'yok' }, now)).toBeNull()
    expect(slaText(fakeT, over)).toBe('or.pm.slaOverdue|or.pm.hours|2')
  })

  it('tekrar metni yalnız geçerli sayıda', () => {
    expect(recurringText(fakeT, { count: 4, days: 30, threshold: 3 })).toBe('or.pm.recurring|4,30')
    expect(recurringText(fakeT, null)).toBeNull()
    expect(recurringText(fakeT, { count: 1, days: 30 })).toBeNull()
  })

  it('bağ hedefi: izleme sekmesi + monitor, SSL → Sertifika Panosu kartı, alarm → Alarm Geçmişi; gizli / silinmiş / okunamaz → yok', () => {
    expect(linkTarget({ kind: 'MONITOR', type: 'http', id: 9, name: 'Ödeme' })).toEqual({ tab: 'http', params: { monitor: '9' } })
    expect(linkTarget({ kind: 'MONITOR', type: 'heartbeat', id: 4, name: 'Gece yedeği' })).toEqual({ tab: 'heartbeat', params: { monitor: '4' } })
    expect(linkTarget({ kind: 'MONITOR', type: 'ssl', id: 2, name: 'www.example.com', target: 'www.example.com' }))
      .toEqual({ tab: 'dashboard', params: { domain: 'www.example.com', open: 'cert' } })
    expect(linkTarget({ kind: 'ALERT', id: 812, name: 'api.example.com' })).toEqual({ tab: 'alerthistory', params: { alert: '812' } })
    expect(linkTarget({ kind: 'MONITOR', hidden: true })).toBeNull()
    expect(linkTarget({ kind: 'ALERT', missing: true })).toBeNull()
    expect(linkTarget({ kind: 'MONITOR', type: 'bilinmeyen', id: 1 })).toBeNull()
    expect(linkState({ kind: 'MONITOR', unavailable: true })).toBe('unavailable')
    expect(linkState(null)).toBeNull()
  })

  it('izleme türleri sunucunun NocType listesiyle aynı (12 tür, nabız dahil)', () => {
    const src = readJavaMain('service/noc/NocType.java')
    const javaTypes = [...src.matchAll(/^\s{4}([A-Z]+)\("/gm)].map((m) => m[1].toLowerCase())
    expect([...LINK_MONITOR_TYPES].sort()).toEqual([...javaTypes].sort())
    expect(LINK_MONITOR_TYPES).toHaveLength(12)
  })

  it('arama metni: izleme ≥ 2 karakter; alarm #id / sayı tek başına yeter; 100 karakterle sınırlı', () => {
    expect(searchQuery('MONITOR', ' a ')).toBeNull()
    expect(searchQuery('MONITOR', 'ab')).toBe('ab')
    expect(searchQuery('ALERT', '#7')).toBe('#7')
    expect(searchQuery('ALERT', '7')).toBe('7')
    expect(searchQuery('ALERT', 'x')).toBeNull()
    expect(searchQuery('MONITOR', 'x'.repeat(150))).toHaveLength(100)
  })

  it('PUT gövdesi: izleme türüyle, alarm türsüz, kaldırma null', () => {
    expect(linkBody(3, { kind: 'MONITOR', type: 'ping', id: 9 })).toEqual({ version: 3, link: { kind: 'MONITOR', id: 9, type: 'ping' } })
    expect(linkBody(3, { kind: 'ALERT', id: 812, type: null })).toEqual({ version: 3, link: { kind: 'ALERT', id: 812 } })
    expect(linkBody(4, null)).toEqual({ version: 4, link: null })
  })
})

function renderCard(p, props = {}) {
  const handlers = { onChange: vi.fn(), onDelete: vi.fn() }
  const view = render(<ProblemCard teamId={12} teamName="Dijital Kanallar SY" problem={p} canWork {...handlers} {...props} />)
  return { ...view, ...handlers }
}

describe('kart', () => {
  it('alarm bağı çipi alarm türünün OKUNUR adını gösterir, ham kodu değil (inceleme 2026-12-24)', () => {
    renderCard(problem({ link: { kind: 'ALERT', type: null, id: 812, name: 'api.example.com', alert_type: 'HTTP_DOWN', resolved: false } }))
    const chip = slot('or-problem-link')
    expect(chip).not.toBeNull()
    expect(chip.textContent).toContain(TR['incov.type.HTTP_DOWN'])
    expect(chip.textContent).not.toContain('HTTP_DOWN')
  })

  it('alanlar yoksa bugünkü kart: SLA rozeti, tekrar notu, bağ çipi YOK; olay düğmesi altta', () => {
    renderCard(problem())
    expect(slot('or-problem-sla')).toBeNull()
    expect(slot('or-problem-recurring')).toBeNull()
    expect(slot('or-problem-link')).toBeNull()
    expect(slot('or-problem-actions').querySelector('[data-slot="or-problem-incident"]')).not.toBeNull()
  })

  it('SLA rozeti: doldu → dikkat tonu ve metin; iki katı → tehlike', () => {
    const due = new Date(Date.now() - 2 * 3600000).toISOString()
    const { unmount } = renderCard(problem({ sla: { state: 'overdue', hours: 4, opened_at: due, due_at: due, escalate_at: due } }))
    expect(slot('or-problem-sla').dataset.tone).toBe('warning')
    expect(slot('or-problem-sla').textContent).toContain('Çözüm süresi doldu')
    unmount()
    renderCard(problem({ sla: { state: 'escalated', hours: 4, opened_at: due, due_at: due, escalate_at: due } }))
    expect(slot('or-problem-sla').dataset.tone).toBe('destructive')
  })

  it('tekrar notu: metin + öneri; olay kaydı düğmesi notun içinde, altta yinelenmez', () => {
    renderCard(problem({ recurring: { count: 4, days: 30, threshold: 3 } }))
    const note = slot('or-problem-recurring')
    expect(note.textContent).toContain(TR['or.pm.recurringBadge'])
    expect(note.textContent).toContain('4 sorun')
    expect(note.querySelector('[data-slot="or-problem-incident"]')).not.toBeNull()
    expect(slot('or-problem-actions').querySelector('[data-slot="or-problem-incident"]')).toBeNull()
  })

  it('görünür izleme bağı tek tıkla izleme detayını açar', () => {
    renderCard(problem({ link: { kind: 'MONITOR', type: 'ping', id: 9, name: 'Ödeme ağ geçidi', target: 'gw.example.com', active: true } }))
    const chip = slot('or-problem-link')
    expect(chip.dataset.state).toBe('visible')
    expect(chip.textContent).toContain('Ödeme ağ geçidi')
    fireEvent.click(chip)
    expect(navEvents).toEqual([{ tab: 'ping', params: { monitor: '9' } }])
  })

  it('gizli bağ: yalnız "görme yetkin yok"; ad / kimlik yok, tıklanmaz', () => {
    renderCard(problem({ link: { kind: 'ALERT', type: null, hidden: true } }))
    const chip = slot('or-problem-link')
    expect(chip.dataset.state).toBe('hidden')
    expect(chip.textContent).toBe(TR['or.pm.linkHidden'])
    expect(chip.tagName).not.toBe('BUTTON')
  })
})

describe('bağ seçici', () => {
  it('yazma beklenir, sonuç seçilince PUT; yanıt kartı günceller', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    or().linkSearch.mockResolvedValue({ success: true, data: { items: [
      { kind: 'MONITOR', type: 'http', id: 9, name: 'Ödeme API', target: 'https://pay.example.com/health', active: true },
    ] } })
    const linked = problem({ version: 4, link: { kind: 'MONITOR', type: 'http', id: 9, name: 'Ödeme API' } })
    or().linkProblem.mockResolvedValue({ success: true, data: { problem: linked } })
    const { onChange } = renderCard(problem())
    fireEvent.click(slot('or-problem-link-open'))
    const input = await waitFor(() => { const i = slot('or-problem-link-search'); expect(i).not.toBeNull(); return i })
    fireEvent.change(input, { target: { value: 'ö' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    expect(or().linkSearch).not.toHaveBeenCalled()       // < 2 karakter
    fireEvent.change(input, { target: { value: 'öd' } })
    fireEvent.change(input, { target: { value: 'ödeme' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    await waitFor(() => expect(or().linkSearch).toHaveBeenCalledTimes(1))
    expect(or().linkSearch.mock.calls[0][1]).toEqual({ kind: 'monitor', q: 'ödeme' })
    const opt = await waitFor(() => { const o = slot('or-problem-link-option'); expect(o).not.toBeNull(); return o })
    expect(opt.textContent).toContain('Ödeme API')
    fireEvent.click(opt)
    await waitFor(() => expect(or().linkProblem).toHaveBeenCalledWith(55, { version: 3, link: { kind: 'MONITOR', id: 9, type: 'http' } }))
    await waitFor(() => expect(onChange).toHaveBeenCalledWith(linked))
  })

  it('alan hatası pencerede kalır; 409 güncel hâli uygular', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    or().linkSearch.mockResolvedValue({ success: true, data: { items: [{ kind: 'ALERT', type: null, id: 812, name: 'api.example.com', alert_type: 'HTTP_DOWN' }] } })
    or().linkProblem.mockResolvedValueOnce({ success: false, status: 400, code: 'VALIDATION_FAILED', fields: { link: 'Bu kayıt bulunamadı ya da görme yetkiniz yok.' } })
    const current = problem({ version: 7 })
    or().linkProblem.mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', current })
    const { onChange } = renderCard(problem())
    fireEvent.click(slot('or-problem-link-open'))
    fireEvent.click(await screen.findByRole('radio', { name: TR['or.pm.kindAlert'] }))
    fireEvent.change(slot('or-problem-link-search'), { target: { value: '#812' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    await waitFor(() => expect(or().linkSearch.mock.calls[0][1]).toEqual({ kind: 'alert', q: '#812' }))
    const opt = await waitFor(() => { const o = slot('or-problem-link-option'); expect(o).not.toBeNull(); return o })
    fireEvent.click(opt)
    await waitFor(() => expect(slot('or-problem-link-error')?.textContent).toContain('görme yetkiniz yok'))
    fireEvent.click(slot('or-problem-link-option'))
    await waitFor(() => expect(onChange).toHaveBeenCalledWith(current))
    expect(slot('or-problem-link-error').textContent).toBe(TR['or.pm.linkChanged'])
  })

  it('bağı kaldır: link null gider', async () => {
    or().linkProblem.mockResolvedValue({ success: true, data: { problem: problem({ version: 5, link: undefined }) } })
    renderCard(problem({ link: { kind: 'ALERT', type: null, id: 812, name: 'api.example.com' } }))
    fireEvent.click(slot('or-problem-link-open'))
    fireEvent.click(await waitFor(() => { const b = slot('or-problem-link-clear'); expect(b).not.toBeNull(); return b }))
    await waitFor(() => expect(or().linkProblem).toHaveBeenCalledWith(55, { version: 3, link: null }))
  })

  it('inceleme B4: kesilen arama "eşleşen yok" demez, "aramayı daraltın" der; sonuç varken de not düşer', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    or().linkSearch.mockResolvedValueOnce({ success: true, data: { items: [], truncated: true } })
    renderCard(problem())
    fireEvent.click(slot('or-problem-link-open'))
    const input = await waitFor(() => { const i = slot('or-problem-link-search'); expect(i).not.toBeNull(); return i })
    fireEvent.change(input, { target: { value: 'api' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    await waitFor(() => expect(slot('or-problem-link-truncated')?.textContent).toBe(TR['or.pm.truncatedEmpty']))
    expect(slot('or-problem-link-empty')).toBeNull()
    or().linkSearch.mockResolvedValueOnce({ success: true, data: { items: [
      { kind: 'MONITOR', type: 'http', id: 9, name: 'Ödeme API', target: 'https://pay.example.com', active: true },
    ], truncated: true } })
    fireEvent.change(input, { target: { value: 'api x' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    await waitFor(() => expect(slot('or-problem-link-truncated')?.textContent).toBe(TR['or.pm.truncated']))
    expect(slots('or-problem-link-option')).toHaveLength(1)
    or().linkSearch.mockResolvedValueOnce({ success: true, data: { items: [] } })   // eski sunucu: alan yok
    fireEvent.change(input, { target: { value: 'api xy' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    await waitFor(() => expect(slot('or-problem-link-empty')).not.toBeNull())
    expect(slot('or-problem-link-truncated')).toBeNull()
  })

  it('arama düşerse "aranamadı" der, "eşleşme yok" demez', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    or().linkSearch.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    renderCard(problem())
    fireEvent.click(slot('or-problem-link-open'))
    fireEvent.change(await waitFor(() => { const i = slot('or-problem-link-search'); expect(i).not.toBeNull(); return i }), { target: { value: 'abc' } })
    await act(async () => { vi.advanceTimersByTime(400) })
    await waitFor(() => expect(slot('or-problem-link-failed')).not.toBeNull())
    expect(slot('or-problem-link-empty')).toBeNull()
    expect(slots('or-problem-link-option')).toHaveLength(0)
  })
})
