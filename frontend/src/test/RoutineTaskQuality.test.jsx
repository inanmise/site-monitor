import { describe, it, expect, vi } from 'vitest'
import { fireEvent, screen } from '@testing-library/react'
import { render } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import { QualityMeta, TaskQualityPanel, InstructionsView } from '../components/oncallroutine/quality/TaskQuality.jsx'
import TaskQualityEditor from '../components/oncallroutine/quality/TaskQualityEditor.jsx'
import { diffTemplates } from '../components/oncallroutine/routineTemplateDiff.js'

/** Nöbet rutini kalite kuralları (paket A, 2026-12-11) — görev paneli, satır rozetleri ve şablon düzenleyici. */

const $ = (slot, root = document) => root.querySelector(`[data-slot="${slot}"]`)
const $$ = (slot, root = document) => [...root.querySelectorAll(`[data-slot="${slot}"]`)]

const measure = { type: 'number', unit: 'ms', min: 0, max: 100, required: true }
const base = (over = {}) => ({ item_id: 7, task_id: 't1', title: 'Kuyruk gecikmesi', state: 'PENDING', ...over })

function panel(item, over = {}) {
  const fns = { onDone: vi.fn(), onQuality: vi.fn(async () => ({ ok: true })), onOpenNote: vi.fn(), onOpenProblem: vi.fn(), onClose: vi.fn() }
  const r = render(<TaskQualityPanel item={item} teamId={1} editable signals={{}} {...fns} {...over} />)
  return { ...fns, unmount: r.unmount }
}

describe('TaskQualityPanel', () => {
  it('zorunlu ölçüm boşken işaret gitmez, alan altında hata; geçerli değerle gider', () => {
    const fns = panel(base({ quality: { measure } }))
    fireEvent.click($('or-q-done'))
    expect(fns.onDone).not.toHaveBeenCalled()
    expect(screen.getByRole('alert').textContent).toBe(EN['or.q.measureRequired'])
    fireEvent.change(document.querySelector('[data-field="measure_value"] input'), { target: { value: '150' } })
    expect($('or-q-alert-preview')).not.toBeNull()
    fireEvent.click($('or-q-done'))
    expect(fns.onDone).toHaveBeenCalledWith({ measureValue: '150', verify: false })
  })

  it('kanıt eksikken düğme kapalı; not eklenince açılır', () => {
    const { rerender } = render(<TaskQualityPanel item={base({ quality: { evidence: 'note' } })} teamId={1} editable signals={{}} />)
    expect($('or-q-done').disabled).toBe(true)
    expect($('or-q-evidence').dataset.ok).toBe('false')
    rerender(<TaskQualityPanel item={base({ quality: { evidence: 'note' }, note: 'yaptım' })} teamId={1} editable signals={{}} />)
    expect($('or-q-done').disabled).toBe(false)
    expect($('or-q-evidence').dataset.ok).toBe('true')
  })

  it('doğrulama: yalnız okunabilen ve koşulu tutan sayaçta öneri; gizli sayaçta asla', () => {
    const verify = { signal: 'open_alerts', op: 'eq', value: 0 }
    const fns = panel(base({ quality: { verify } }), { signals: { open_alerts: { value: 0 } } })
    expect($('or-q-verify').dataset.state).toBe('met')
    fireEvent.click($('or-q-verify-done'))
    expect(fns.onDone).toHaveBeenCalledWith({ measureValue: null, verify: true })
    fns.unmount()
    const hidden = panel(base({ quality: { verify } }), { signals: { open_alerts: { hidden: true } } })
    expect($('or-q-verify').dataset.state).toBe('unknown')
    expect($('or-q-verify-done')).toBeNull()
    hidden.unmount()
    panel(base({ quality: { verify } }), { signals: { open_alerts: { value: 4 } } })
    expect($('or-q-verify').dataset.state).toBe('notMet')
    expect($('or-q-verify-done')).toBeNull()
  })

  it('alt adım işaretlemesi onQuality step çağırır; yapılmış adım kişi ve saatle', () => {
    const steps = [{ id: 'a', text: 'Panoyu aç' }, { id: 'b', text: 'Kuyruğa bak' }]
    const fns = panel(base({ quality: { steps }, steps_done: { a: { by_name: 'Ayşe Yılmaz', at: '2026-12-11T06:00:00Z' } } }))
    expect($$('or-q-step').map((s) => s.dataset.checked)).toEqual(['true', 'false'])
    expect($$('or-q-step')[0].textContent).toContain('Ayşe Yılmaz')
    fireEvent.click($$('or-q-step')[1].querySelector('button[role="checkbox"]'))
    expect(fns.onQuality).toHaveBeenCalledWith(expect.objectContaining({ item_id: 7 }), 'step', { stepId: 'b', checked: true })
  })

  it('aralık dışı ölçüm: hazır doldurulmuş sorun önerisi', () => {
    const fns = panel(base({ state: 'DONE', measure_value: '150', measure_alert: true, quality: { measure } }))
    fireEvent.click($('or-q-alert-problem'))
    expect(fns.onOpenProblem).toHaveBeenCalledWith('Kuyruk gecikmesi: measured value 150 ms, expected range 0–100 ms.')
  })

  it('dört göz: işaretleyen kendisi onaylayamaz, başkası onaylar', () => {
    const mine = panel(base({ state: 'DONE', state_by_me: true, quality: { four_eyes: true } }))
    expect($('or-q-approval').dataset.state).toBe('awaiting')
    expect($('or-q-approve')).toBeNull()
    mine.unmount()
    const fns = panel(base({ state: 'DONE', state_by_me: false, quality: { four_eyes: true } }))
    fireEvent.click($('or-q-approve'))
    expect(fns.onQuality).toHaveBeenCalledWith(expect.anything(), 'approve', { approve: true })
  })
})

describe('QualityMeta rozetleri', () => {
  it('kalitesiz satırda hiçbir rozet yok', () => {
    render(<QualityMeta item={base()} editable />)
    expect(document.body.textContent).toBe('')
  })
  it('ölçüm, doğrulama, onay ve adım ilerlemesi', () => {
    render(<QualityMeta editable item={base({
      state: 'DONE', measure_value: '150', measure_alert: true, verified_signal: 'open_alerts', verified_value: 0,
      approved_by_name: 'Mehmet Demir (Altyapı / Uzman)', approved_at: '2026-12-11T07:00:00Z', steps_done: { a: {} },
      quality: { measure, verify: { signal: 'open_alerts', op: 'eq', value: 0 }, four_eyes: true, steps: [{ id: 'a', text: 'x' }, { id: 'b', text: 'y' }] },
    })} />)
    expect($('or-q-measure').dataset.alert).toBe('true')
    expect($('or-q-verified')).not.toBeNull()
    expect($('or-q-approved').textContent).toContain('Mehmet Demir (Altyapı / Uzman)')
    expect($('or-q-steps-progress').textContent).toContain('1 / 2')
  })
})

describe('InstructionsView', () => {
  it('ham HTML metin olarak çizilir, javascript bağlantısı bağlantı olmaz', () => {
    render(<InstructionsView text={'# Adımlar\n- <img src=x onerror=alert(1)>\n- [git](javascript:alert(1))\n- [pano](https://pano.example/a)'} />)
    expect(document.querySelector('img')).toBeNull()
    const links = [...document.querySelectorAll('a')]
    expect(links).toHaveLength(1)
    expect(links[0].getAttribute('href')).toBe('https://pano.example/a')
  })
})

describe('TaskQualityEditor', () => {
  it('ölçüm türü seçilince alan açılır; değişiklik yalnız ilgili anahtarı yamalar', () => {
    const onChange = vi.fn()
    render(<TaskQualityEditor task={{ id: 't1', title: 'x' }} errors={{}} tp="template.0.0" signalDefs={[]} onChange={onChange} />)
    const sel = $('or-tpl-measure-type').querySelector('select') || $('or-tpl-measure-type')
    fireEvent.change(sel, { target: { value: 'number' } })
    expect(onChange).toHaveBeenCalled()
    const [patch] = onChange.mock.calls[0]
    expect(patch.measure.type).toBe('number')
  })
})

describe('şablon sürüm farkı', () => {
  it('kalite değişikliği parçalarıyla listelenir', () => {
    const sec = (task) => ({ sections: [{ id: 's', title: 'Sabah', tasks: [{ id: 't1', title: 'Kuyruk', frequency: 'DAILY', required: true, ...task }] }] })
    const d = diffTemplates(sec({}), sec({ evidence: 'note', four_eyes: true }))
    expect(d.tasks.quality).toEqual([{ id: 't1', title: 'Kuyruk', parts: ['evidence', 'four_eyes'] }])
  })
})
