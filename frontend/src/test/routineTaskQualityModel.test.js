import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { DONE_KEEP_OPEN_CODES, doneErrorField, keepQualityPanelOpen } from '../components/oncallroutine/quality/taskQualityModel.js'
import {
  EVIDENCE, MAX_ABS, MAX_INSTRUCTIONS, MAX_ITEM_IMAGES, MAX_MEASURE_TEXT, MAX_STEP, MAX_STEPS, MAX_UNIT,
  MAX_VERIFY_VALUE, MEASURE_TYPES, VERIFY_OPS, alertProblemNote, approvalView, checkMeasure, doneNeedsPanel,
  evidenceSatisfied, hasQuality, inlineParts, instructionBlocks, limitNumber, measureDisplay, parseMeasureNumber,
  qualityDraftOf, qualityWire, rangeText, stepsProgress, validateQuality, verifyState,
} from '../components/oncallroutine/quality/taskQualityModel.js'
import { QUALITY_PARTS } from '../components/oncallroutine/routineTemplateDiff.js'

/**
 * Nöbet rutini kalite kuralları (paket A, 2026-12-11) — istemci modeli. Sabitler ve liste değerleri Java'daki TEK kaynağı
 * (OnCallRoutineQuality / OnCallRoutineCodes) okur; iki taraf ayrışırsa kırmızı.
 */

const Q_SRC = readJavaMain('service/oncallroutine/OnCallRoutineQuality.java')
const CODES_SRC = readJavaMain('service/oncallroutine/OnCallRoutineCodes.java')

const javaInt = (src, name) => {
  const m = new RegExp(`static final (?:int|long) ${name}\\s*=\\s*([0-9_]+)L?;`).exec(src)
  if (!m) throw new Error(`${name} yok`)
  return Number(m[1].replace(/_/g, ''))
}
const javaList = (src, name) => {
  const m = new RegExp(`static final List<String> ${name}\\s*=\\s*List\\.of\\(([^)]*)\\)`).exec(src)
  if (!m) throw new Error(`${name} yok`)
  return [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1])
}
const t = (k, ...a) => (TR[k] || k).replace(/\{(\d)\}/g, (_, i) => String(a[Number(i)] ?? ''))

describe('kalite modeli — sunucu sözleşmesi', () => {
  it('sınırlar ve listeler Java ile aynı', () => {
    expect(MAX_INSTRUCTIONS).toBe(javaInt(Q_SRC, 'MAX_INSTRUCTIONS'))
    expect(MAX_STEPS).toBe(javaInt(Q_SRC, 'MAX_STEPS'))
    expect(MAX_STEP).toBe(javaInt(Q_SRC, 'MAX_STEP'))
    expect(MAX_UNIT).toBe(javaInt(Q_SRC, 'MAX_UNIT'))
    expect(MAX_MEASURE_TEXT).toBe(javaInt(Q_SRC, 'MAX_MEASURE_TEXT'))
    expect(MAX_VERIFY_VALUE).toBe(javaInt(Q_SRC, 'MAX_VERIFY_VALUE'))
    expect(MAX_ITEM_IMAGES).toBe(javaInt(CODES_SRC, 'MAX_ITEM_IMAGES'))
    expect(MAX_ABS).toBe(1e15)
    expect([...MEASURE_TYPES]).toEqual(javaList(Q_SRC, 'MEASURE_TYPES'))
    expect([...EVIDENCE]).toEqual(javaList(Q_SRC, 'EVIDENCE'))
    expect([...VERIFY_OPS]).toEqual(javaList(Q_SRC, 'VERIFY_OPS'))
  })

  it('her tür / kanıt / koşul / parça için TR ve EN metni var', () => {
    const keys = [
      ...MEASURE_TYPES.map((x) => `or.q.type.${x}`),
      ...EVIDENCE.map((x) => `or.q.evidence.${x}`),
      ...EVIDENCE.filter((x) => x !== 'none').map((x) => `or.q.evidenceNeeded.${x}`),
      ...VERIFY_OPS.map((x) => `or.q.op.${x}`),
      ...QUALITY_PARTS.map((x) => `or.q.part.${x}`),
      ...['number', 'yesno', 'text'].map((x) => `or.q.measureProblem.${x}`),
    ]
    for (const k of keys) {
      expect(TR[k], k).toBeTruthy()
      expect(EN[k], k).toBeTruthy()
    }
  })
})

describe('sayı okuma (sunucu parseNumber aynası)', () => {
  it.each([
    ['12', 12], ['12,5', 12.5], ['12.5', 12.5], [' -3 ', -3], ['+4', 4], ['1 000', 1000], ['1.000', 1],
    ['', null], ['1,2,3', null], ['abc', null], ['-', null], ['1e3', null], ['x'.repeat(41), null], ['2000000000000000', null],
  ])('%s → %s', (raw, want) => {
    expect(parseMeasureNumber(raw)).toBe(want)
  })
  it('limitNumber: boş null, geçersiz NaN', () => {
    expect(limitNumber('')).toBeNull()
    expect(Number.isNaN(limitNumber('a'))).toBe(true)
    expect(limitNumber('5,5')).toBe(5.5)
  })
})

describe('düzenleyici biçimi', () => {
  it('kalitesiz görev boş kalır, gidiş-dönüş yalnız tanımlı anahtarları taşır', () => {
    expect(qualityDraftOf({ id: 'a', title: 'x' })).toEqual({})
    expect(qualityWire({ id: 'a', title: 'x' })).toEqual({})
    expect(hasQuality({ id: 'a' })).toBe(false)
    const task = {
      measure: { type: 'number', unit: 'ms', min: 0, max: 100, required: true },
      evidence: 'note_or_image', instructions: '# Başlık', steps: [{ id: 'p-1', text: 'Bak' }],
      verify: { signal: 'open_alerts', op: 'eq', value: 0 }, four_eyes: true,
    }
    const draft = qualityDraftOf(task)
    expect(hasQuality(draft)).toBe(true)
    expect(qualityWire({ ...draft })).toEqual(task)
  })

  it('doğrulama hataları alanın anahtarıyla yazılır', () => {
    const errors = {}
    validateQuality(errors, 'template.0.0', {
      measure: { type: 'number', min: '10', max: '5' },
      steps: [{ id: 'p-1', text: '' }],
      verify: { signal: 'nope', op: 'eq', value: '2000000' },
    }, ['open_alerts'])
    expect(errors['template.0.0.measure.max'].k).toBe('or.q.v.limitOrder')
    expect(errors['template.0.0.steps.0.text'].k).toBe('or.q.v.stepEmpty')
    expect(errors['template.0.0.verify.signal'].k).toBe('or.q.v.verifySignal')
    expect(errors['template.0.0.verify.value'].k).toBe('or.q.v.verifyValue')
  })
})

describe('gün satırı', () => {
  const measure = { type: 'number', unit: 'ms', min: 0, max: 100, required: true }

  it('ölçüm denetimi: boş, geçersiz, aralık içi / dışı', () => {
    expect(checkMeasure(measure, '')).toEqual({ empty: true })
    expect(checkMeasure(measure, 'abc')).toEqual({ problem: 'number' })
    expect(checkMeasure(measure, '50')).toEqual({ ok: true, value: '50', alert: false })
    expect(checkMeasure(measure, '150')).toEqual({ ok: true, value: '150', alert: true })
    expect(checkMeasure({ type: 'yesno' }, 'Evet')).toEqual({ ok: true, value: 'yes', alert: false })
    expect(checkMeasure({ type: 'yesno' }, 'belki')).toEqual({ problem: 'yesno' })
    expect(checkMeasure({ type: 'text' }, 'a'.repeat(501))).toEqual({ problem: 'text' })
  })

  it('kanıt: not / görsel / ikisinden biri', () => {
    const q = (evidence) => ({ quality: { evidence } })
    expect(evidenceSatisfied({ ...q('note'), note: ' ' })).toBe(false)
    expect(evidenceSatisfied({ ...q('note'), note: 'tamam' })).toBe(true)
    expect(evidenceSatisfied({ ...q('image'), note: 'tamam' })).toBe(false)
    expect(evidenceSatisfied({ ...q('image'), evidence_images: [{ id: 1 }] })).toBe(true)
    expect(evidenceSatisfied({ ...q('note_or_image'), evidence_images: [{ id: 1 }] })).toBe(true)
    expect(evidenceSatisfied({})).toBe(true)
  })

  it('panel gerekliliği: ölçüm ya da eksik kanıt; yalnız adım / doğrulama tik yolunu değiştirmez', () => {
    expect(doneNeedsPanel({})).toBe(false)
    expect(doneNeedsPanel({ quality: { steps: [{ id: 'a', text: 'x' }] } })).toBe(false)
    expect(doneNeedsPanel({ quality: { verify: { signal: 'open_alerts', op: 'eq', value: 0 } } })).toBe(false)
    expect(doneNeedsPanel({ quality: { measure } })).toBe(true)
    expect(doneNeedsPanel({ quality: { evidence: 'note' } })).toBe(true)
    expect(doneNeedsPanel({ quality: { evidence: 'note' }, note: 'x' })).toBe(false)
  })

  it('doğrulama: gizli / okunamayan / kısmi sayaç hiçbir zaman öneri vermez', () => {
    const v = { signal: 'open_alerts', op: 'eq', value: 0 }
    expect(verifyState(v, { open_alerts: { value: 0 } })).toBe('met')
    expect(verifyState(v, { open_alerts: { value: 2 } })).toBe('notMet')
    expect(verifyState(v, { open_alerts: { hidden: true } })).toBe('unknown')
    expect(verifyState(v, { open_alerts: { value: null, error: 'unavailable' } })).toBe('unknown')
    expect(verifyState(v, { open_alerts: { value: 0, partial: true } })).toBe('unknown')
    expect(verifyState(v, {})).toBe('unknown')
    expect(verifyState({ signal: 'open_alerts', op: 'lte', value: 3 }, { open_alerts: { value: 3 } })).toBe('met')
    expect(verifyState({ signal: 'open_alerts', op: 'gt', value: 3 }, { open_alerts: { value: 3 } })).toBe('notMet')
  })

  it('dört göz görünümü', () => {
    const base = { quality: { four_eyes: true } }
    expect(approvalView({}).needed).toBe(false)
    expect(approvalView({ ...base, state: 'DONE', state_by_me: false })).toMatchObject({ awaiting: true, canApprove: true })
    expect(approvalView({ ...base, state: 'DONE', state_by_me: true })).toMatchObject({ awaiting: true, canApprove: false, byMeTick: true })
    expect(approvalView({ ...base, state: 'DONE', approved_at: 'x', approved_by_me: true }))
      .toMatchObject({ approved: true, awaiting: false, canUnapprove: true })
    expect(approvalView({ ...base, state: 'PENDING' })).toMatchObject({ awaiting: false, canApprove: false })
  })

  it('ilerleme, gösterim, aralık, önerilen sorun notu', () => {
    const item = {
      title: 'Kuyruk', measure_value: '150',
      quality: { measure, steps: [{ id: 'a', text: 'x' }, { id: 'b', text: 'y' }] }, steps_done: { a: { by_name: 'A' } },
    }
    expect(stepsProgress(item)).toEqual({ done: 1, total: 2 })
    expect(measureDisplay(item)).toEqual({ text: '150 ms' })
    expect(measureDisplay({ measure_value: 'yes', quality: { measure: { type: 'yesno' } } })).toEqual({ key: 'or.q.yes' })
    expect(rangeText(measure)).toBe('0–100 ms')
    expect(rangeText({ type: 'percent', max: 5 })).toBe('≤ 5 %')
    expect(alertProblemNote(t, item)).toBe('Kuyruk: ölçülen değer 150 ms, beklenen aralık 0–100 ms.')
  })
})

describe('talimat çizimi güvenli', () => {
  it('blok ayrıştırma', () => {
    expect(instructionBlocks('# Başlık\n- a\n- b\n\n1. bir\n2. iki\nparagraf\nsürer')).toEqual([
      { kind: 'h', text: 'Başlık' },
      { kind: 'ul', items: ['a', 'b'] },
      { kind: 'ol', start: 1, items: ['bir', 'iki'] },
      { kind: 'p', text: 'paragraf sürer' },
    ])
  })
  it('satır içi: kalın, kod, yalnız http(s) bağlantı; ham HTML metindir', () => {
    expect(inlineParts('**kalın** ve `kod`')).toEqual([
      { kind: 'bold', text: 'kalın' }, { kind: 'text', text: ' ve ' }, { kind: 'code', text: 'kod' },
    ])
    expect(inlineParts('[aç](https://x.example/a)')).toEqual([{ kind: 'link', text: 'aç', href: 'https://x.example/a' }])
    expect(inlineParts('[kötü](javascript:alert(1))').every((p) => p.kind === 'text')).toBe(true)
    expect(inlineParts('<img src=x onerror=1>')).toEqual([{ kind: 'text', text: '<img src=x onerror=1>' }])
  })
  it('uzun eşsiz işaretlerde sınırlı süre', () => {
    const s = '**'.repeat(2000)
    const t0 = performance.now()
    inlineParts(s)
    instructionBlocks(`${'- '.repeat(1000)}\n`.repeat(4))
    expect(performance.now() - t0).toBeLessThan(500)
  })
})

describe('sameItem kalite alanlarını görür', () => {
  it('sürüm aynı kalsa da adım / onay / ölçüm değişimi farklı sayılır', async () => {
    const { sameItem } = await import('../components/oncallroutine/routineModel.js')
    const a = { key: 'DAY:d:t', state: 'DONE', version: 3, quality: { steps: [{ id: 'a', text: 'x' }] }, steps_done: {} }
    expect(sameItem(a, { ...a })).toBe(true)
    expect(sameItem(a, { ...a, steps_done: { a: { by_name: 'A' } } })).toBe(false)
    expect(sameItem(a, { ...a, approved_at: '2026-12-11T07:00:00Z' })).toBe(false)
    expect(sameItem(a, { ...a, measure_value: '5' })).toBe(false)
    expect(sameItem(a, { ...a, evidence_images: [{ id: 1 }] })).toBe(false)
  })
})

describe('keepQualityPanelOpen (inceleme 2026-12-11 #8)', () => {
  it('alan / kalite kuralı reddinde açık; başarı, belirsiz, düşen niyet ve gün hatasında kapanır', () => {
    for (const code of DONE_KEEP_OPEN_CODES) expect(keepQualityPanelOpen({ ok: false, res: { success: false, code } })).toBe(true)
    expect(keepQualityPanelOpen({ ok: true })).toBe(false)
    expect(keepQualityPanelOpen({ ok: false, stale: true })).toBe(false)
    expect(keepQualityPanelOpen({ ok: false, superseded: true })).toBe(false)
    expect(keepQualityPanelOpen({ ok: false, res: { success: false, code: 'DAY_COMPLETED' } })).toBe(false)
    expect(keepQualityPanelOpen({ ok: false, res: { success: false, status: 0, code: 'NETWORK_ERROR' } })).toBe(false)
    expect(keepQualityPanelOpen(undefined)).toBe(false)
    expect(doneErrorField({ field: 'measure_value' })).toBe('measure_value')
    expect(doneErrorField({ code: 'VERIFY_NOT_MET' })).toBeNull()
  })
  it('istemci listesi sunucunun kalite kodlarını içerir', () => {
    const src = readJavaMain('service/oncallroutine/OnCallRoutineCodes.java')
    for (const code of DONE_KEEP_OPEN_CODES.filter((c) => c !== 'VALIDATION_FAILED')) expect(src).toContain(`"${code}"`)
  })
})
