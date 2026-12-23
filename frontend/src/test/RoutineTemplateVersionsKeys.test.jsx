import { describe, it, expect, vi, afterEach } from 'vitest'
import { render } from './test-utils.jsx'

/**
 * Nöbet rutini şablon sürüm farkı — satır anahtarları benzersiz (inceleme 2026-12-24): aynı görevin "etkin" (`tc-`) ve
 * "ilgili kişiler" (`tct-`) değişikliği aynı sürümde olunca React anahtarı çakışmaz, iki satır da çizilir.
 */
import { DiffView } from '../components/oncallroutine/TemplateVersionsDialog.jsx'
import { diffTemplates } from '../components/oncallroutine/routineTemplateDiff.js'

const task = (id, title, extra = {}) => ({
  id, title, description: '', links: [], signals: [], required: true, active: true, frequency: 'DAILY', weekday: null,
  monthly_rule: null, month_day: null, nth: null, window_from: null, window_to: null, ...extra,
})
const tpl = (tasks) => ({ v: 1, sections: [{ id: 's-a', title: 'Gün başlangıcı', window_from: null, window_to: null, tasks }] })

afterEach(() => { vi.restoreAllMocks() })

describe('DiffView — benzersiz satır anahtarları', () => {
  it('aynı görevin etkinlik ve ilgili kişi değişikliği: iki satır, yinelenen anahtar uyarısı yok', () => {
    const errors = vi.spyOn(console, 'error').mockImplementation(() => {})
    const before = tpl([task('t-1', 'Panoları kontrol et', { active: true, contact_user_ids: [] })])
    const after = tpl([task('t-1', 'Panoları kontrol et', { active: false, contact_user_ids: ['u-1', 'u-2'] })])
    const diff = diffTemplates(before, after, { names: new Map([['u-1', 'Ayşe Yılmaz']]) })
    expect(diff.tasks.active).toHaveLength(1)
    expect(diff.tasks.contacts).toHaveLength(1)
    const { container } = render(<DiffView diff={diff} />)
    const lines = [...container.querySelectorAll('[data-slot="or-tpl-ver-change"]')].map((li) => li.textContent)
    expect(lines).toHaveLength(2)
    expect(lines.some((l) => l.includes('Ayşe Yılmaz'))).toBe(true)
    expect(lines.filter((l) => l.includes('Panoları kontrol et'))).toHaveLength(2)
    const dupKey = errors.mock.calls.some((c) => c.some((a) => typeof a === 'string' && a.includes('same key')))
    expect(dupKey).toBe(false)
  })
})
