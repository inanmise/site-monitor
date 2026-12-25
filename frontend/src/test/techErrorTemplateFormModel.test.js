import { describe, it, expect } from 'vitest'
import {
  sampleValues, sectionItemCount, sectionPreviewItems, topLevelSections,
} from '../components/techerror/templateFormModel.js'
import { hostOf } from '../components/techerror/techErrorModel.js'

// Şablon düzenleyicinin form önizlemesi + "Başka kanaldan bölüm al" saf kuralları (2026-12-25, paket D).
describe('templateFormModel — sectionItemCount', () => {
  it('her bölüm türü için öğe sayısı', () => {
    expect(sectionItemCount({ kind: 'metrics', fields: [{ id: 'a' }, { id: 'b' }] })).toBe(2)
    expect(sectionItemCount({ kind: 'images', slots: [{ id: 'a' }] })).toBe(1)
    expect(sectionItemCount({ kind: 'summary', lines: ['x', 'y', 'z'] })).toBe(3)
    expect(sectionItemCount({ kind: 'table', rows: [{ id: 'r1' }, { id: 'r2' }], columns: [{ id: 'c1' }, { id: 'c2' }, { id: 'c3' }] })).toBe(6)
    expect(sectionItemCount({ kind: 'table', rows: [{ id: 'r1' }], columns: [] })).toBe(1)
    expect(sectionItemCount({ kind: 'trend', series: ['a', 'b'] })).toBe(2)
    expect(sectionItemCount({ kind: 'text', text: '  ' })).toBe(0)
    expect(sectionItemCount({ kind: 'text', text: 'Not' })).toBe(1)
    expect(sectionItemCount({ kind: 'issues' })).toBe(1)
  })

  it('bilinmeyen / bozuk bölüm 0', () => {
    expect(sectionItemCount(null)).toBe(0)
    expect(sectionItemCount('x')).toBe(0)
    expect(sectionItemCount({ kind: 'yeni' })).toBe(0)
    expect(sectionItemCount({ kind: 'metrics' })).toBe(0)
  })
})

describe('templateFormModel — sectionPreviewItems', () => {
  it('gösterge alanları tür ve otomatik hesap bayrağıyla; etiket ham kalır', () => {
    expect(sectionPreviewItems({ kind: 'metrics', fields: [
      { id: 'a', label: '{kanal} adedi', type: 'number' },
      { id: 'b', type: 'percent', calc: { kind: 'ratio', num: 'a', den: 'c' } },
    ] })).toEqual([
      { id: 'a', label: '{kanal} adedi', type: 'number', calc: false },
      { id: 'b', label: '', type: 'percent', calc: true },
    ])
  })

  it('görsel yuvaları yarım / tam, özet cümleleri, tablo satırları, trend serileri', () => {
    expect(sectionPreviewItems({ kind: 'images', slots: [{ id: 's1', label: 'A', width: 'full' }, { id: 's2', label: 'B' }] }))
      .toEqual([{ id: 's1', label: 'A', type: 'full' }, { id: 's2', label: 'B', type: 'half' }])
    expect(sectionPreviewItems({ kind: 'summary', lines: ['Bir', null] }))
      .toEqual([{ id: 'l0', label: 'Bir', type: 'line' }, { id: 'l1', label: '', type: 'line' }])
    expect(sectionPreviewItems({ kind: 'table', rows: [{ id: 'g', label: 'Grup', group: true }, { id: 'r', label: 'Satır' }] }))
      .toEqual([{ id: 'g', label: 'Grup', type: 'group' }, { id: 'r', label: 'Satır', type: 'row' }])
    expect(sectionPreviewItems({ kind: 'trend', series: ['x'] })).toEqual([{ id: 'x', label: 'x', type: 'series' }])
  })

  it('metin / anomali / bozuk bölümde öğe listesi yok', () => {
    expect(sectionPreviewItems({ kind: 'text', text: 'x' })).toEqual([])
    expect(sectionPreviewItems({ kind: 'issues' })).toEqual([])
    expect(sectionPreviewItems(null)).toEqual([])
  })
})

describe('templateFormModel — sampleValues', () => {
  const tpl = { sections: [
    { id: 'm', kind: 'metrics', fields: [
      { id: 'total', type: 'number' },
      { id: 'errors', type: 'number' },
      { id: 'outage', type: 'number' },
      { id: 'other', type: 'number' },
      { id: 'rate', type: 'percent', calc: { kind: 'ratio', num: 'errors', den: 'total', minus: 'outage' } },
      { id: 'sla', type: 'percent', target: 99.95, better: 'higher' },
      { id: 'plain-pct', type: 'percent' },
      { id: 'had', type: 'yesno' },
      { id: 'note', type: 'textarea' },
    ] },
    { id: 't', kind: 'text', text: 'x' },
  ] }

  it('yalnız payda büyük, pay / diğer sayılar küçük, çıkarılan sabit; hesaplanan alan boş', () => {
    const v = sampleValues(tpl)
    expect(v.fields.total).toBe(1250000)
    expect(v.fields.outage).toBe(300)
    expect(v.fields.errors).toBe(1200)
    expect(v.fields.other).toBe(1350)
    expect(v.fields.errors).toBeLessThan(v.fields.total)
    expect('rate' in v.fields).toBe(false)
  })

  it('yüzde hedefi varsa hedef, yoksa %1,5; evet/hayır "Evet"; metin verilmezse boş', () => {
    const v = sampleValues(tpl)
    expect(v.fields.sla).toBe(99.95)
    expect(v.fields['plain-pct']).toBe(1.5)
    expect(v.fields.had).toBe(true)
    expect('note' in v.fields).toBe(false)
    expect(sampleValues(tpl, { textSample: 'Örnek' }).fields.note).toBe('Örnek')
  })

  it('rapor değer biçimi döner; bozuk şablonda boş değerler', () => {
    const empty = { fields: {}, units: {}, targets: {}, texts: {}, tables: {}, scale_ok: {} }
    expect(sampleValues(null)).toEqual(empty)
    expect(sampleValues({ sections: 'x' })).toEqual(empty)
    expect(Object.keys(sampleValues(tpl)).sort()).toEqual(['fields', 'scale_ok', 'tables', 'targets', 'texts', 'units'])
  })

  it('aynı şablon her çağrıda aynı örneği verir', () => {
    expect(sampleValues(tpl)).toEqual(sampleValues(tpl))
  })
})

describe('templateFormModel — topLevelSections', () => {
  it('özet kartına gömülü gösterge bölümü üst düzeyde çizilmez', () => {
    const tpl = { sections: [
      { id: 'sum', kind: 'summary', lines: [] },
      { id: 'hosted', kind: 'metrics', host: 'sum', fields: [{ id: 'a', type: 'number' }] },
      { id: 'own', kind: 'metrics', fields: [{ id: 'b', type: 'number' }] },
    ] }
    expect(topLevelSections(tpl, hostOf).map((s) => s.id)).toEqual(['sum', 'own'])
  })

  it('hostOf verilmezse hepsi; bozuk şablonda boş', () => {
    const tpl = { sections: [{ id: 'a', kind: 'text' }, null, { id: 'b', kind: 'text' }] }
    expect(topLevelSections(tpl).map((s) => s.id)).toEqual(['a', 'b'])
    expect(topLevelSections(null)).toEqual([])
  })
})
