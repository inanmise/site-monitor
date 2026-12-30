import { describe, expect, it } from 'vitest'
import { javaStringTable, readJavaMain, readJavaTest } from './helpers/javaTable.js'
import { calcResults } from '../components/techerror/techErrorModel.js'
import {
  FIELD_SEARCH_LIMIT, PROGRESS_FIGURE_TYPES, emptyNavItems, isNextEmptyShortcut, nextEmptyItem, progressPercent,
  progressView, readyItemKey, reportProgress, searchEntries, searchFields, channelReadiness,
} from '../components/techerror/progress/progressModel.js'

// Doluluk ölçüsünün tek doğruluk tablosu Java testindedir (TechErrorReadinessTest.PROGRESS_TABLE) — iki taraf ayrışamaz.
const SRC = readJavaTest('service/techerror/TechErrorReadinessTest.java')
const json = (s) => (s == null ? null : JSON.parse(s.replace(/'/g, '"')))
const TEMPLATE = json(javaStringTable(SRC, 'PROGRESS_TEMPLATE')[0][0])
const TABLE = javaStringTable(SRC, 'PROGRESS_TABLE')

function measure(values, slotsCsv, previous) {
  const v = values || {}
  const calc = calcResults(TEMPLATE, v.fields, previous, v.targets, v.issues)
  const images = (slotsCsv || '').split(',').map((s) => s.trim()).filter(Boolean).map((slot_id) => ({ slot_id }))
  return reportProgress({ template: TEMPLATE, values: v, calc, images })
}

describe('doluluk ölçüsü — Java ile ortak doğruluk tablosu', () => {
  it('tablo okunur ve dolu', () => {
    expect(TEMPLATE.sections).toHaveLength(6)
    expect(TABLE.length).toBeGreaterThanOrEqual(10)
  })

  for (const row of TABLE) {
    const [name, values, slots, previous, filled, total] = row
    it(name, () => {
      const p = measure(json(values), slots, json(previous))
      expect(p).not.toBeNull()
      expect([p.filled, p.total]).toEqual([Number(filled), Number(total)])
    })
  }

  it('sayılan türler Java ile aynı', () => {
    const main = readJavaMain('service/techerror/TechErrorReadiness.java')
    const m = main.match(/FIGURE_TYPES = Set\.of\(([^)]*)\)/)
    const java = m[1].split(',').map((s) => s.trim().replace(/"/g, '')).sort()
    expect([...PROGRESS_FIGURE_TYPES].sort()).toEqual(java)
  })

  it('görseller bilinmiyorsa ölçü yok', () => {
    expect(reportProgress({ template: TEMPLATE, values: {}, calc: {}, images: null })).toBeNull()
    expect(reportProgress({ template: null, values: {}, calc: {}, images: [] })).toBeNull()
  })

  it('düzenleyici taslağı yarım saat aralığını sayar (saklı raporda olamaz)', () => {
    const p = measure({ issues: { iss: [{ id: 'k1', topic: 'A', start: '09:00' }] } }, '', null)
    // başlangıç dolu, bitiş boş: +2 toplam, +1 dolu; tarih ikisi varken sorulur
    expect([p.filled, p.total]).toEqual([1, 11])
  })
})

describe('yüzde ve görünüm', () => {
  it('aşağı yuvarlanır, toplam 0 → yok', () => {
    expect(progressPercent({ filled: 199, total: 200 })).toBe(99)
    expect(progressPercent({ filled: 200, total: 200 })).toBe(100)
    expect(progressPercent({ filled: 0, total: 0 })).toBeNull()
    expect(progressPercent(null)).toBeNull()
  })

  it('yeşil yalnız rapor hazırken; bilinmez hiçbir zaman tamam değil', () => {
    expect(progressView(null, { known: true }).state).toBe('unknown')
    // Hazırlık yalnız alıcı bilgisi yüzünden bilinmiyorsa ölçü kesindir: sayılar gösterilir ama asla "hazır" (yeşil) değil
    expect(progressView({ filled: 9, total: 9 }, { known: false, ready: false })).toEqual({ state: 'full', percent: 100, filled: 9, total: 9 })
    expect(progressView(null, { known: false }).percent).toBeNull()
    expect(progressView({ filled: 9, total: 9 }, { known: true, ready: false }).state).toBe('full')
    expect(progressView({ filled: 9, total: 9 }, { known: true, ready: true }).state).toBe('ready')
    expect(progressView({ filled: 3, total: 9 }, { known: true, ready: false })).toEqual({ state: 'partial', percent: 33, filled: 3, total: 9 })
    expect(progressView({ filled: 0, total: 0 }, { known: true, ready: false }).state).toBe('empty')
  })
})

describe('sıradaki boş alan', () => {
  const items = [
    { kind: 'field', severity: 'empty', sectionId: 'fig', fieldId: 'tx' },
    { kind: 'scale', severity: 'warning', sectionId: 'fig', fieldId: 'err' },
    { kind: 'slot', severity: 'empty', sectionId: 'img', slotId: 's1' },
    { kind: 'topic', severity: 'empty', sectionId: 'iss', issueId: 'k1', part: 'outage_id', index: 0 },
    { kind: 'teamEmail', severity: 'empty', sectionId: null },
  ]
  const nav = emptyNavItems({ items })

  it('yalnız boş maddeler; uyarı ve alıcı maddeleri gezilmez', () => {
    expect(nav.map((it) => it.kind)).toEqual(['field', 'slot', 'topic'])
    expect(emptyNavItems(null)).toEqual([])
  })

  it('imleçten sonrakine geçer, sonda başa döner', () => {
    expect(nextEmptyItem(nav, null).index).toBe(0)
    expect(nextEmptyItem(nav, { key: readyItemKey(nav[0]), index: 0 }).index).toBe(1)
    expect(nextEmptyItem(nav, { key: readyItemKey(nav[2]), index: 2 }).index).toBe(0)
  })

  it('gidilen madde dolduysa aynı sıradakine geçer', () => {
    const after = nav.filter((_, i) => i !== 1)            // yuva dolduruldu
    expect(nextEmptyItem(after, { key: readyItemKey(nav[1]), index: 1 }).item).toBe(nav[2])
    expect(nextEmptyItem(after, { key: 'yok', index: 7 }).index).toBe(1)
  })

  it('boş liste → madde yok', () => {
    expect(nextEmptyItem([], null)).toEqual({ item: null, index: -1 })
  })

  it('kısayol Alt+N; Ctrl / ⌘ / Shift / IME ile değil', () => {
    expect(isNextEmptyShortcut({ altKey: true, key: 'n', code: 'KeyN' })).toBe(true)
    expect(isNextEmptyShortcut({ altKey: true, key: '˜', code: 'KeyN' })).toBe(true)   // Mac Option ölü tuşu
    expect(isNextEmptyShortcut({ altKey: true, key: 'N' })).toBe(true)
    expect(isNextEmptyShortcut({ altKey: false, key: 'n', code: 'KeyN' })).toBe(false)
    expect(isNextEmptyShortcut({ altKey: true, ctrlKey: true, key: 'n', code: 'KeyN' })).toBe(false)
    expect(isNextEmptyShortcut({ altKey: true, metaKey: true, key: 'n', code: 'KeyN' })).toBe(false)
    expect(isNextEmptyShortcut({ altKey: true, shiftKey: true, key: 'N', code: 'KeyN' })).toBe(false)
    expect(isNextEmptyShortcut({ altKey: true, key: 'n', code: 'KeyN', isComposing: true })).toBe(false)
    expect(isNextEmptyShortcut({ altKey: true, key: 'Process', keyCode: 229 })).toBe(false)
    expect(isNextEmptyShortcut({ altKey: true, key: 'm', code: 'KeyM' })).toBe(false)
  })
})

describe('alan arama', () => {
  const values = { issues: { iss: [{ id: 'k1', topic: 'Ödeme kesintisi' }, { id: 'k2', topic: '' }] } }
  const entries = searchEntries(TEMPLATE, values, {
    resolve: (s) => (s || '').replace('{kanal}', 'Mobil'),
    topicTitle: (s, i, n) => i.topic || `Konu ${n + 1}`,
  })

  it('bölümler, alanlar, yuvalar, konular; gömülü alanın hedefi ev sahibi kartı', () => {
    const kinds = new Set(entries.map((e) => e.kind))
    expect(kinds).toEqual(new Set(['section', 'field', 'slot', 'topic']))
    const unc = entries.find((e) => e.key === 'f:unc')
    expect(unc.target).toEqual({ sectionId: 'exec', topic: null, selector: '[data-field="values.unc"]' })
    const s1 = entries.find((e) => e.key === 'i:s1')
    expect(s1.target.selector).toBe('[data-slot="te-image-slot"][data-slot-id="s1"]')
    const k1 = entries.find((e) => e.key === 't:iss:k1')
    expect(k1.target).toEqual({ sectionId: 'iss', topic: ['iss', 'k1'], selector: '[id="te-iss-iss-k1-topic"]' })
    expect(entries.find((e) => e.key === 't:iss:k2').label).toBe('Konu 2')
    const sec = entries.find((e) => e.key === 's:un')
    expect(sec.target.sectionId).toBe('exec')
    expect(sec.target.selector).toBe('[data-section="exec"] [data-slot="te-section-toggle"]')
  })

  it('Türkçe katlanır: büyük İ / küçük ı, aksan farkı aranmaz', () => {
    expect(searchFields(entries, 'İŞLEM').items.map((e) => e.key)).toEqual(['f:tx'])
    expect(searchFields(entries, 'odeme').items.map((e) => e.key)).toEqual(['t:iss:k1'])
    expect(searchFields(entries, 'GORSEL').items.map((e) => e.kind)).toContain('section')
  })

  it('her kelime adda ya da bölüm başlığında; önce adı sorgu ile başlayanlar', () => {
    const r = searchFields(entries, 'kesinti')
    expect(r.items[0].label.toLowerCase().startsWith('kesinti')).toBe(true)
    expect(searchFields(entries, 'verileri teknik').items.map((e) => e.key)).toEqual(['f:err'])
  })

  it('boş sorgu sonuç vermez; sonuç sınırlı, toplam söylenir', () => {
    expect(searchFields(entries, '   ')).toEqual({ items: [], total: 0 })
    const many = Array.from({ length: 30 }, (_, i) => ({ kind: 'field', key: `f:${i}`, label: `Alan ${i}`, section: '' }))
    const r = searchFields(many, 'alan')
    expect(r.items).toHaveLength(FIELD_SEARCH_LIMIT)
    expect(r.total).toBe(30)
  })

  it('muaf alan (bağlı soru Hayır) aranmaz — formda çizilmez', () => {
    const keysOf = (v) => searchEntries(TEMPLATE, v).map((e) => e.key)
    expect(keysOf({ fields: { had: true } })).toContain('f:oe')
    expect(keysOf({ fields: { had: false } })).not.toContain('f:oe')
  })

  it('şablon yoksa arama girdisi yok', () => {
    expect(searchEntries(null, {})).toEqual([])
  })
})

describe('kanal listesi doluluğu (sunucu period_report.readiness)', () => {
  it('rapor ve doluluk varsa yüzde aşağı yuvarlanır', () => {
    expect(channelReadiness({ id: 7, readiness: { filled: 2, total: 3 } })).toEqual({ filled: 2, total: 3, percent: 66 })
    expect(channelReadiness({ id: 7, readiness: { filled: 3, total: 3 } })).toEqual({ filled: 3, total: 3, percent: 100 })
    expect(channelReadiness({ id: 7, readiness: { filled: 0, total: 9 } })).toEqual({ filled: 0, total: 9, percent: 0 })
  })

  it('eski sunucu (alan yok), rapor yok, toplam 0 ya da bozuk değer → çizilmez', () => {
    expect(channelReadiness(null)).toBeNull()
    expect(channelReadiness({ id: 7 })).toBeNull()
    expect(channelReadiness({ readiness: { filled: 1, total: 2 } })).toBeNull()
    expect(channelReadiness({ id: 7, readiness: null })).toBeNull()
    expect(channelReadiness({ id: 7, readiness: { filled: 0, total: 0 } })).toBeNull()
    expect(channelReadiness({ id: 7, readiness: { filled: -1, total: 2 } })).toBeNull()
    expect(channelReadiness({ id: 7, readiness: { filled: '1', total: 2 } })).toBeNull()
    expect(channelReadiness({ id: 7, readiness: { filled: 1.5, total: 2 } })).toBeNull()
  })

  it('dolu > toplam olursa toplama kırpılır (asla %100 üstü)', () => {
    expect(channelReadiness({ id: 7, readiness: { filled: 9, total: 4 } })).toEqual({ filled: 4, total: 4, percent: 100 })
  })
})
