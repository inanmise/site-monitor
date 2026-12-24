import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Nöbet rutini şablon düzenleyicisinde yazma maliyeti (2026-12-24 inceleme): bir görevin başlığına yazmak YALNIZ o
 * görevin bölüm kartını yeniden çizer; öteki bölümler (memo'lu `SectionCard`, hata imzası karşılaştırması) çizilmez.
 * Ölçü: her bölüm kartı çizildiğinde bölümün saat aralığı metni `windowLabel` ile kurulur — bölümlere AYRI aralık verilir,
 * çağrının argümanı hangi bölümün çizildiğini söyler (görevlerin aralığı yok, görev satırı çağırmaz).
 */
const renders = vi.hoisted(() => ({ byWindow: new Map() }))
vi.mock('../components/oncallroutine/templateEditorModel.js', async (importOriginal) => {
  const m = await importOriginal()
  return {
    ...m,
    windowLabel: (t, from, to) => {
      const key = `${from}-${to}`
      renders.byWindow.set(key, (renders.byWindow.get(key) || 0) + 1)
      return m.windowLabel(t, from, to)
    },
  }
})

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      template: vi.fn(), saveTemplate: vi.fn(), templateVersions: vi.fn(), templateVersion: vi.fn(), sampleTemplate: vi.fn(),
      saveSettings: vi.fn(),
    },
  }),
}))

import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { resetUnsavedWorkForTests } from '../utils/unsavedWork.js'
import RoutineTemplateEditor from '../components/oncallroutine/RoutineTemplateEditor.jsx'

const r = () => api.oncallRoutines
const task = (id, title) => ({
  id, title, description: '', links: [], signals: [], required: true, active: true, frequency: 'DAILY', weekday: null,
  monthly_rule: null, month_day: null, nth: null, window_from: null, window_to: null,
})
const TEMPLATE = {
  v: 1,
  sections: [
    { id: 's-1', title: 'Gün başlangıcı', window_from: '08:00', window_to: '10:00', tasks: [task('t-1', 'Küme izleme'), task('t-2', 'Olay kayıtları')] },
    { id: 's-2', title: 'Gün içi', window_from: '12:00', window_to: '14:00', tasks: [task('t-3', 'Alarmların takibi')] },
  ],
}
const LIMITS = { sections: 30, tasks: 300, active_tasks: 200, links_per_task: 20, title: 200, description: 2000, signals_per_task: 4 }
const loaded = () => ({
  success: true,
  data: {
    configured: true, template: JSON.parse(JSON.stringify(TEMPLATE)), template_version: 3, template_updated_by_name: 'Ayşe Yılmaz',
    template_updated_at: '2026-11-25T07:00:00', template_unreadable: false, settings: {}, settings_version: 1,
    can_edit_template: true, limits: LIMITS, signal_defs: [],
  },
})
const S1 = '08:00-10:00'
const S2 = '12:00-14:00'
const count = (key) => renders.byWindow.get(key) || 0
const titleInput = (sid, tid) => document.querySelector(`[data-field="template.${sid}.${tid}.title"] input`)

beforeEach(() => {
  vi.clearAllMocks()
  renders.byWindow.clear()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  localStorage.setItem('sm.storage.owner', 'ayse')
  resetUnsavedWorkForTests()
  r().template.mockResolvedValue(loaded())
  r().saveTemplate.mockImplementation(async (_id, body) => ({ success: true, data: { template: body.template, template_version: 4, changed: true, summary: {} } }))
  r().templateVersions.mockResolvedValue({ success: true, data: [] })
})
afterEach(() => { resetUnsavedWorkForTests() })

describe('şablon düzenleyici — yazma maliyeti', () => {
  it('bir görevin başlığına yazmak yalnız o bölümü çizer; öteki bölüm kartı yeniden çizilmez', async () => {
    render(<RoutineTemplateEditor teamId={10} teamName="Kanal Destek" canEdit />)
    await waitFor(() => expect(titleInput('s-1', 't-1')).not.toBeNull())
    await waitFor(() => expect(count(S2)).toBeGreaterThan(0))
    const s1Before = count(S1)
    const s2Before = count(S2)
    let text = 'Küme izleme'
    for (const ch of ' gece') {
      text += ch
      fireEvent.change(titleInput('s-1', 't-1'), { target: { value: text } })
    }
    await waitFor(() => expect(titleInput('s-1', 't-1').value).toBe('Küme izleme gece'))
    // Düzenlenen bölüm her tuşta çizilir (denetimli giriş harf kaybetmez)
    expect(count(S1)).toBeGreaterThanOrEqual(s1Before + 5)
    // Öteki bölümün kartı hiç çizilmez (değişmeyen bölüm nesnesi + aynı hata imzası)
    expect(count(S2)).toBe(s2Before)
  })

  it("kayıt denemesi öteki bölümdeki zorunlu hatayı gösterir (imza değişince memo'lu kart yeniden çizilir)", async () => {
    render(<RoutineTemplateEditor teamId={10} teamName="Kanal Destek" canEdit />)
    await waitFor(() => expect(titleInput('s-2', 't-3')).not.toBeNull())
    // s-2'deki görevin başlığı boşaltılır, sonra s-1'de yazılır: "zorunlu" hata kayıt denemesine dek gizli
    fireEvent.change(titleInput('s-2', 't-3'), { target: { value: '' } })
    fireEvent.change(titleInput('s-1', 't-1'), { target: { value: 'Küme izleme 2' } })
    expect(titleInput('s-2', 't-3').getAttribute('aria-invalid')).not.toBe('true')
    fireEvent.click(document.querySelector('[data-slot="or-tpl-save"]'))
    await waitFor(() => expect(titleInput('s-2', 't-3').getAttribute('aria-invalid')).toBe('true'))
    expect(r().saveTemplate).not.toHaveBeenCalled()
    // Düzeltince kayıt gider
    fireEvent.change(titleInput('s-2', 't-3'), { target: { value: 'Alarmların takibi' } })
    fireEvent.click(document.querySelector('[data-slot="or-tpl-save"]'))
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(1))
    expect(r().saveTemplate.mock.calls[0][1].template.sections[0].tasks[0].title).toBe('Küme izleme 2')
  })
})
