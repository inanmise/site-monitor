import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, fireEvent, waitFor, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      template: vi.fn(), saveTemplate: vi.fn(), templateVersions: vi.fn(), templateVersion: vi.fn(), sampleTemplate: vi.fn(),
      saveSettings: vi.fn(), linkSearch: vi.fn(),
    },
  }),
}))

import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import { resetUnsavedWorkForTests } from '../utils/unsavedWork.js'
import RoutineTemplateEditor from '../components/oncallroutine/RoutineTemplateEditor.jsx'
import { expectWraps } from './helpers/cardWrap.js'

/**
 * Şablon düzenleyicisinde göreve izleme bağı (N-B, 2026-12-25): seçici yalnız `monitor_refs` gönderen sunucuda çizilir;
 * arama `scope=team` ile takımın izlemelerini ister; seçim / bağ kaldırma / otomatik tamamlama kayıt gövdesine girer;
 * sertifika ve kanıt isteyen görevde otomatik tamamlama kapalıdır; okunamayan bağ adıyla değil durumuyla görünür.
 */
const r = () => api.oncallRoutines
const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const OWNER = 'ayse'
const LONG_NAME = 'Mobil Şube Para Transferi Uçtan Uca Sentetik Kontrolü (Kanal Destek / Hazırlık Ortamı Ön Yüz)'
const task = (id, title, extra = {}) => ({
  id, title, description: '', links: [], signals: [], required: true, active: true, frequency: 'DAILY', weekday: null,
  monthly_rule: null, month_day: null, nth: null, window_from: null, window_to: null, ...extra,
})
const template = (t1Extra = {}) => ({
  v: 1,
  sections: [{ id: 's-1', title: 'Gün başlangıcı', window_from: null, window_to: null, tasks: [task('t-1', 'Küme izleme', t1Extra), task('t-2', 'Olay kayıtları')] }],
})
const LIMITS = { sections: 30, tasks: 300, active_tasks: 200, links_per_task: 20, title: 200, description: 2000, signals_per_task: 4 }
const loaded = (extra = {}, t1Extra = {}) => ({
  success: true,
  data: {
    configured: true, template: template(t1Extra), template_version: 7, template_updated_by_name: 'Ayşe Yılmaz',
    template_updated_at: '2026-11-25T07:00:00', template_unreadable: false, settings: {}, settings_version: 1,
    can_edit_template: true, limits: LIMITS, signal_defs: [], ...extra,
  },
})

const picker = (tid = 't-1') => document.querySelector(`[data-slot="or-tpl-task"][data-task="${tid}"] [data-slot="or-tpl-monitor"]`)
const saveBtn = () => document.querySelector('[data-slot="or-tpl-save"]')
const savedTask = (tid = 't-1') => r().saveTemplate.mock.calls.at(-1)?.[1]?.template.sections[0].tasks.find((t) => t.id === tid)

async function mount(props = {}) {
  const utils = render(<RoutineTemplateEditor teamId={10} teamName="Kanal Destek" canEdit {...props} />)
  await waitFor(() => expect(document.querySelector('[data-slot="or-tpl-editor"]')).not.toBeNull())
  return utils
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  localStorage.setItem('sm.storage.owner', OWNER)
  resetUnsavedWorkForTests()
  r().saveTemplate.mockImplementation(async (_id, body) => ({ success: true, data: { template: body.template, template_version: 8, changed: true, summary: {} } }))
  r().templateVersions.mockResolvedValue({ success: true, data: [] })
})
afterEach(() => { resetUnsavedWorkForTests() })

describe('izleme bağı — sunucu desteği', () => {
  it('eski sunucu (monitor_refs yok): seçici çizilmez', async () => {
    r().template.mockResolvedValue(loaded())
    await mount()
    expect(document.querySelector('[data-slot="or-tpl-task"][data-task="t-1"]')).not.toBeNull()
    expect(picker()).toBeNull()
  })

  it('monitor_refs gelir: bağsız görev "İzleme bağla" gösterir', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: {} }))
    await mount()
    const box = picker()
    expect(box).not.toBeNull()
    expect(box.dataset.state).toBe('none')
    expect(box.querySelector('[data-slot="or-tpl-monitor-none"]').textContent).toBe(TR['or.mon.tpl.none'])
    expect(box.querySelector('[data-slot="or-tpl-monitor-pick"]')).not.toBeNull()
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto"]')).toBeNull()
  })
})

describe('izleme seçimi', () => {
  it('arama takım kapsamıyla gider; yalnız izleme satırları listelenir; seçim kayda girer', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: {} }))
    r().linkSearch.mockResolvedValue({
      success: true,
      data: {
        items: [
          { kind: 'MONITOR', type: 'http', id: 41, name: LONG_NAME, target: 'https://mobil.example.com/transfer', active: true },
          { kind: 'ALERT', type: 'http', id: 9, name: 'Bir alarm' },
          { kind: 'MONITOR', type: 'bilinmeyen', id: 3, name: 'Tanımsız tür' },
        ],
        truncated: false,
      },
    })
    await mount()
    fireEvent.click(picker().querySelector('[data-slot="or-tpl-monitor-pick"]'))
    const dialog = await waitFor(() => { const d = document.querySelector('[data-slot="or-tpl-monitor-dialog"]'); expect(d).not.toBeNull(); return d })
    expect(dialog.dataset.state).toBe('idle')
    fireEvent.change(dialog.querySelector('[data-slot="or-tpl-monitor-search"]'), { target: { value: 'transfer' } })
    await waitFor(() => expect(r().linkSearch).toHaveBeenCalled())
    expect(r().linkSearch).toHaveBeenCalledWith(10, { kind: 'monitor', q: 'transfer', scope: 'team' }, expect.objectContaining({ signal: expect.anything() }))
    const options = await waitFor(() => {
      const o = document.querySelectorAll('[data-slot="or-tpl-monitor-option"]')
      expect(o.length).toBe(1)
      return o
    })
    expect(options[0].dataset.type).toBe('http')
    expect(options[0].textContent).toContain(LONG_NAME)
    fireEvent.click(options[0])
    await waitFor(() => expect(document.querySelector('[data-slot="or-tpl-monitor-dialog"]')).toBeNull())

    const box = picker()
    expect(box.dataset.state).toBe('ok')
    const name = box.querySelector('[data-slot="or-tpl-monitor-name"]')
    expect(name.textContent).toBe(LONG_NAME)
    expectWraps(name, 'bağlı izleme adı')
    // görev başlığında bağ rozeti
    expect(document.querySelector('[data-slot="or-tpl-task"][data-task="t-1"] [data-slot="or-tpl-monitor-badge"]')).not.toBeNull()

    fireEvent.click(saveBtn())
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(1))
    expect(savedTask().monitor).toEqual({ type: 'http', id: 41 })
    expect('monitor' in savedTask('t-2')).toBe(false)
  })

  it('arama hatası okunamadı der, "eşleşme yok" demez', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: {} }))
    r().linkSearch.mockResolvedValue({ success: false, status: 500, code: 'INTERNAL_ERROR', error: 'Arama şu an yapılamadı — biraz sonra yeniden deneyin.' })
    await mount()
    fireEvent.click(picker().querySelector('[data-slot="or-tpl-monitor-pick"]'))
    const dialog = await waitFor(() => { const d = document.querySelector('[data-slot="or-tpl-monitor-dialog"]'); expect(d).not.toBeNull(); return d })
    fireEvent.change(dialog.querySelector('[data-slot="or-tpl-monitor-search"]'), { target: { value: 'ping' } })
    await waitFor(() => expect(document.querySelector('[data-slot="or-tpl-monitor-failed"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="or-tpl-monitor-empty"]')).toBeNull()
  })
})

describe('mevcut bağ', () => {
  it('okunabilen bağ adıyla; otomatik tamamlama açılır ve kayda girer; bağ kaldırılır', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: { 'ping:12': { name: 'Çekirdek yönlendirici', target: '10.0.0.1', active: true } } },
      { monitor: { type: 'ping', id: 12 } }))
    await mount()
    let box = picker()
    expect(box.dataset.state).toBe('ok')
    expect(box.querySelector('[data-slot="or-tpl-monitor-name"]').textContent).toBe('Çekirdek yönlendirici')
    const sw = box.querySelector('[data-slot="or-tpl-monitor-auto"]')
    expect(sw).not.toBeNull()
    expect(sw).not.toBeDisabled()
    expect(sw.getAttribute('aria-checked')).toBe('false')
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto-hint"]').textContent).toBe(TR['or.mon.autoHint'])
    fireEvent.click(sw)
    await waitFor(() => expect(picker().dataset.auto).toBe('true'))
    expect(picker().querySelector('[data-slot="or-tpl-monitor-auto-badge"]')).not.toBeNull()
    fireEvent.click(saveBtn())
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(1))
    expect(savedTask().monitor).toEqual({ type: 'ping', id: 12, auto_complete: true })

    box = picker()
    fireEvent.click(box.querySelector('[data-slot="or-tpl-monitor-clear"]'))
    await waitFor(() => expect(picker().dataset.state).toBe('none'))
    fireEvent.click(saveBtn())
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(2))
    expect(savedTask().monitor).toBeUndefined()
  })

  it('görme izni olmayan / silinmiş / okunamayan bağ durumuyla görünür, sessizce silinmez', async () => {
    const cases = [
      ['hidden', { hidden: true }, 'or.mon.hidden'],
      ['missing', { missing: true }, 'or.mon.missing'],
      ['unavailable', { unavailable: true }, 'or.mon.unavailable'],
    ]
    for (const [state, ref, key] of cases) {
      r().template.mockResolvedValue(loaded({ monitor_refs: { 'dns:5': ref } }, { monitor: { type: 'dns', id: 5 } }))
      const utils = await mount()
      const box = picker()
      expect(box.dataset.state).toBe(state)
      expect(box.querySelector('[data-slot="or-tpl-monitor-name"]').textContent).toBe(tr(key, TR['alh.mtype.dns']))
      expect(box.querySelector('[data-slot="or-tpl-monitor-name"]').textContent).not.toContain('#5')
      utils.unmount()
    }
  })

  it('sertifika bağında otomatik tamamlama kapalı ve nedeni yazılı', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: { 'ssl:3': { name: 'api.example.com', target: 'api.example.com:443', active: true } } },
      { monitor: { type: 'ssl', id: 3 } }))
    await mount()
    const box = picker()
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto"]')).toBeDisabled()
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto-hint"]').textContent).toBe(TR['or.mon.tpl.autoSsl'])
  })

  it('kanıt isteyen görevde otomatik tamamlama kapalı', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: { 'http:8': { name: 'Portal', target: 'https://portal.example.com', active: true } } },
      { monitor: { type: 'http', id: 8 }, evidence: 'note' }))
    await mount()
    const box = picker()
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto"]')).toBeDisabled()
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto-hint"]').textContent).toBe(TR['or.mon.tpl.autoBlocked'])
  })

  it('salt okuyan değiştir / kaldır düğmesi görmez', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: { 'ping:12': { name: 'Çekirdek yönlendirici', active: true } }, can_edit_template: false },
      { monitor: { type: 'ping', id: 12 } }))
    await mount({ canEdit: false })
    const box = picker()
    expect(box).not.toBeNull()
    expect(box.querySelector('[data-slot="or-tpl-monitor-change"]')).toBeNull()
    expect(box.querySelector('[data-slot="or-tpl-monitor-clear"]')).toBeNull()
    expect(box.querySelector('[data-slot="or-tpl-monitor-auto"]')).toBeDisabled()
  })

  it('sunucu alan hatası bağın altında görünür', async () => {
    r().template.mockResolvedValue(loaded({ monitor_refs: { 'ping:12': { missing: true } } }, { monitor: { type: 'ping', id: 12 } }))
    r().saveTemplate.mockResolvedValueOnce({
      success: false, status: 400, code: 'VALIDATION_FAILED', error: 'Bağlı izleme bulunamadı ya da takımınıza ait değil.',
      field: 'template.s-1.t-1.monitor', fields: { 'template.s-1.t-1.monitor': 'Bağlı izleme bulunamadı ya da takımınıza ait değil.' },
    })
    await mount()
    // değişiklik olmadan kayıt kapalı — görev başlığına dokunup kaydı dene
    const title = document.querySelector('[data-field="template.s-1.t-2.title"] input')
    fireEvent.change(title, { target: { value: 'Olay kayıtları (gözden geçirildi)' } })
    fireEvent.click(saveBtn())
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(1))
    const err = await waitFor(() => { const e = picker().querySelector('[data-slot="or-tpl-monitor-error"]'); expect(e).not.toBeNull(); return e })
    expect(err.textContent).toBe('Bağlı izleme bulunamadı ya da takımınıza ait değil.')
    expect(within(picker()).getByRole('alert')).toBe(err)
  })
})
