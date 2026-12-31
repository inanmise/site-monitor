import { describe, expect, it } from 'vitest'
import {
  TEMPLATE_MAX_CHARS, copySuffix, dropIndex, duplicateItem, duplicateSection, idFactory, importSection, itemPosition,
  moveItem, moveTo, reorderSection, rewriteLine, stepItem, templateChars, withCopySuffix,
} from '../components/techerror/templateEditOps.js'
import { LIMITS, allSlots, isValidId } from '../components/techerror/techErrorModel.js'
import { readJavaMain } from './helpers/javaTable.js'

// Şablon düzenleyicinin taslak işlemleri (paket D): sıralama, kopyalama, başka kanaldan bölüm alma.
const TPL = () => ({
  lang: 'tr',
  title: '{kanal} — {ay} {yil}',
  sections: [
    { id: 'exec', kind: 'summary', title: 'Yönetici özeti', lines: ['Toplam {f:total} işlem.', 'Oran {f:rate}.'], tiles: ['total', 'rate'] },
    {
      id: 'm1', kind: 'metrics', title: 'Veriler', fields: [
        { id: 'total', label: 'Toplam işlem', type: 'number' },
        { id: 'errs', label: 'Hata adedi', type: 'number' },
        { id: 'had', label: 'Kesinti oldu mu?', type: 'yesno' },
        { id: 'oerr', label: 'Kesinti hataları', type: 'number', skip_if_no: 'had' },
      ],
    },
    {
      id: 'm2', kind: 'metrics', title: 'Oranlar', host: 'exec', fields: [
        { id: 'rate', label: 'Hata oranı', type: 'percent', calc: { kind: 'ratio', num: 'errs', den: 'total' } },
      ],
    },
    { id: 'iss', kind: 'issues', title: 'Anomaliler', item_title: '{konu}', ratio_of: 'errs', ask_time: true },
    { id: 'img', kind: 'images', title: 'Görseller', slots: [{ id: 'g1', label: 'Grafik 1', width: 'half' }, { id: 'g2', label: 'Grafik 2', width: 'full' }] },
    { id: 'img2', kind: 'images', title: 'Günlük', slots: [{ id: 'g3', label: 'Günlük grafik', width: 'full' }] },
    { id: 'tr', kind: 'trend', title: 'Trend', series: ['total', 'rate'] },
    { id: 'tb', kind: 'table', title: 'Tablo', columns: [{ id: 'c1', label: 'Sütun', type: 'number' }], rows: [{ id: 'r1', label: 'Satır' }] },
  ],
})
// Belirleyici kimlik: sabit zaman + sayaçlı "rastgele"
const det = () => { let n = 0; return { now: 1_000_000, rand: () => (++n % 997) / 1000 } }

describe('moveTo / dropIndex', () => {
  it('taşır, sınırı kırpar, değişiklik yoksa aynı dizi', () => {
    const a = ['a', 'b', 'c', 'd']
    expect(moveTo(a, 0, 2)).toEqual(['b', 'c', 'a', 'd'])
    expect(moveTo(a, 3, 0)).toEqual(['d', 'a', 'b', 'c'])
    expect(moveTo(a, 1, 99)).toEqual(['a', 'c', 'd', 'b'])
    expect(moveTo(a, 2, 2)).toBe(a)
    expect(moveTo(a, -1, 0)).toBe(a)
  })
  it('bırakılan yerin yeni sırası', () => {
    expect(dropIndex(0, 2, 'before')).toBe(1)
    expect(dropIndex(0, 2, 'after')).toBe(2)
    expect(dropIndex(3, 1, 'before')).toBe(1)
    expect(dropIndex(3, 1, 'after')).toBe(2)
    expect(dropIndex(1, 1, 'after')).toBe(1)
  })
})

describe('bölüm sıralama', () => {
  it('bölümü taşır, kimlikler değişmez', () => {
    const d = TPL()
    const out = reorderSection(d, 'tr', 1)
    expect(out.sections.map((s) => s.id)).toEqual(['exec', 'tr', 'm1', 'm2', 'iss', 'img', 'img2', 'tb'])
    expect(reorderSection(d, 'exec', 0)).toBe(d)
    expect(reorderSection(d, 'yok', 0)).toBe(d)
  })
})

describe('alan / yuva taşıma', () => {
  it('bölüm içinde taşır', () => {
    const r = moveItem(TPL(), 'fields', 'had', 'm1', 0)
    expect(r.draft.sections[1].fields.map((f) => f.id)).toEqual(['had', 'total', 'errs', 'oerr'])
  })
  it('aynı türden başka bölüme taşır', () => {
    const r = moveItem(TPL(), 'fields', 'errs', 'm2', 1)
    expect(r.draft.sections[1].fields.map((f) => f.id)).toEqual(['total', 'had', 'oerr'])
    expect(r.draft.sections[2].fields.map((f) => f.id)).toEqual(['rate', 'errs'])
  })
  it('başka türden bölüme, bölümün son öğesini ve dolu hedefe taşımaz', () => {
    expect(moveItem(TPL(), 'fields', 'errs', 'img', 0).error).toBe('kind')
    expect(moveItem(TPL(), 'fields', 'rate', 'm1', 0).error).toBe('last')
    const d = TPL()
    d.sections[2].fields = Array.from({ length: LIMITS.fieldsPerSection }, (_, i) => ({ id: `x${i}`, label: `X${i}`, type: 'number' }))
    expect(moveItem(d, 'fields', 'errs', 'm2', 0).error).toBe('full')
    expect(moveItem(TPL(), 'fields', 'yok', 'm1', 0).error).toBe('missing')
  })
  it('klavye adımı sınırda komşu aynı türden bölüme geçer', () => {
    let d = TPL()
    let r = stepItem(d, 'fields', 'total', -1)
    expect(r.error).toBe('edge')
    r = stepItem(d, 'fields', 'oerr', 1)
    expect(r.draft.sections[2].fields.map((f) => f.id)).toEqual(['oerr', 'rate'])
    expect(itemPosition(r.draft, 'fields', 'oerr')).toMatchObject({ index: 0, count: 2 })
    expect(itemPosition(r.draft, 'fields', 'oerr').section.id).toBe('m2')
    d = r.draft
    r = stepItem(d, 'fields', 'oerr', -1)
    expect(r.draft.sections[1].fields.map((f) => f.id)).toEqual(['total', 'errs', 'had', 'oerr'])
    // Görsel yuvaları: ilk görsel bölümün sonundan sonrakinin başına (araya giren başka türler atlanır)
    r = stepItem(TPL(), 'slots', 'g2', 1)
    expect(r.draft.sections[5].slots.map((s) => s.id)).toEqual(['g2', 'g3'])
    expect(stepItem(TPL(), 'slots', 'g3', 1).error).toBe('edge')
    // Son öğe bölümden çıkamaz
    expect(stepItem(TPL(), 'slots', 'g3', -1).error).toBe('last')
  })
})

describe('kopya adı ve kimlikler', () => {
  it('şablon diline göre ek, sınır korunur', () => {
    expect(copySuffix('tr')).toBe(' (kopya)')
    expect(copySuffix('en')).toBe(' (copy)')
    expect(withCopySuffix('Veriler', 'tr', 200)).toBe('Veriler (kopya)')
    expect(withCopySuffix('', 'en', 200)).toBe('(copy)')
    const long = 'a'.repeat(200)
    const out = withCopySuffix(long, 'tr', 200)
    expect(out.length).toBe(200)
    expect(out.endsWith(' (kopya)')).toBe(true)
    // Vekil çift (emoji) bölünmez
    const emoji = '😀'.repeat(150)
    expect(Array.from(withCopySuffix(emoji, 'tr', 100)).length).toBe(100)
  })
  it('kimlik üreticisi aynı işlemde bile tekrar etmez ve geçerli kimlik verir', () => {
    // "Rastgele" hep aynı dönerse bile üretilen kimlikler çakışmaz
    const idf = idFactory(TPL(), 1_000_000, () => 0.5)
    const ids = Array.from({ length: 10 }, () => idf('f'))
    expect(new Set(ids).size).toBe(10)
    ids.forEach((id) => expect(isValidId(id)).toBe(true))
  })
})

describe('bölüm kopyalama', () => {
  it('metrik bölümü: yeni kimlikler, iç bağ kopyaya, dış bağ aynı', () => {
    const d = TPL()
    const r = duplicateSection(d, 'm1', det())
    expect(r.error).toBeUndefined()
    const copy = r.draft.sections[2]
    expect(copy.id).toBe(r.id)
    expect(copy.title).toBe('Veriler (kopya)')
    const oldIds = new Set(d.sections.flatMap((s) => [s.id, ...(s.fields || []).map((f) => f.id)]))
    expect(oldIds.has(copy.id)).toBe(false)
    copy.fields.forEach((f) => expect(oldIds.has(f.id)).toBe(false))
    // oerr → had bağı kopyanın kendi "had" alanına
    const had = copy.fields.find((f) => f.label === 'Kesinti oldu mu?')
    const oerr = copy.fields.find((f) => f.label === 'Kesinti hataları')
    expect(oerr.skip_if_no).toBe(had.id)
    // Asıl bölüm değişmedi
    expect(r.draft.sections[1]).toEqual(d.sections[1])
  })
  it('hesaplı bölüm: dışarıya başvuran hesap aynı kalır, gömülme korunur', () => {
    const r = duplicateSection(TPL(), 'm2', det())
    const copy = r.draft.sections[3]
    expect(copy.host).toBe('exec')
    expect(copy.fields[0].calc).toEqual({ kind: 'ratio', num: 'errs', den: 'total' })
    expect(copy.fields[0].id).not.toBe('rate')
  })
  it('özet, tablo ve görsel bölümleri: başvurular dışarıda kalır, iç kimlikler yeni', () => {
    let r = duplicateSection(TPL(), 'exec', det())
    expect(r.draft.sections[1].lines).toEqual(['Toplam {f:total} işlem.', 'Oran {f:rate}.'])
    expect(r.draft.sections[1].tiles).toEqual(['total', 'rate'])
    r = duplicateSection(TPL(), 'tb', det())
    const tb = r.draft.sections[r.draft.sections.length - 1]
    expect(tb.columns[0].id).not.toBe('c1')
    expect(tb.rows[0].id).not.toBe('r1')
    r = duplicateSection(TPL(), 'img', det())
    expect(allSlots(r.draft)).toHaveLength(5)
    expect(new Set(allSlots(r.draft).map((s) => s.id)).size).toBe(5)
  })
  it('İngilizce şablonda ek İngilizce', () => {
    const d = { ...TPL(), lang: 'en' }
    expect(duplicateSection(d, 'm1', det()).draft.sections[2].title).toBe('Veriler (copy)')
  })
  it('sınırlar: bölüm, yuva, boyut', () => {
    const many = TPL()
    while (many.sections.length < LIMITS.sections) many.sections.push({ id: `t${many.sections.length}`, kind: 'text', title: 'T', text: '' })
    expect(duplicateSection(many, 'm1').error).toBe('sections')
    const slots = TPL()
    slots.sections[4].slots = Array.from({ length: 38 }, (_, i) => ({ id: `s${i}`, label: `S${i}`, width: 'half' }))
    expect(duplicateSection(slots, 'img').error).toBe('slots')
    const big = TPL()
    big.sections.push({ id: 'txt', kind: 'text', title: 'Uzun', text: 'x'.repeat(TEMPLATE_MAX_CHARS - templateChars(big) - 120) })
    expect(templateChars(big)).toBeLessThanOrEqual(TEMPLATE_MAX_CHARS)
    expect(duplicateSection(big, 'txt').error).toBe('size')
    expect(duplicateSection(TPL(), 'yok').error).toBe('missing')
  })
})

describe('alan / yuva kopyalama', () => {
  it('alan: hemen arkasına, yeni kimlik, ek, hesap ve bağ aynı', () => {
    let r = duplicateItem(TPL(), 'fields', 'oerr', det())
    const f = r.draft.sections[1].fields
    expect(f.map((x) => x.label)).toEqual(['Toplam işlem', 'Hata adedi', 'Kesinti oldu mu?', 'Kesinti hataları', 'Kesinti hataları (kopya)'])
    expect(f[4].skip_if_no).toBe('had')
    expect(f[4].id).toBe(r.id)
    r = duplicateItem(TPL(), 'fields', 'rate', det())
    expect(r.draft.sections[2].fields[1].calc).toEqual({ kind: 'ratio', num: 'errs', den: 'total' })
  })
  it('yuva: genişlik aynı, sınır', () => {
    const r = duplicateItem(TPL(), 'slots', 'g1', det())
    expect(r.draft.sections[4].slots[1]).toMatchObject({ label: 'Grafik 1 (kopya)', width: 'half' })
    const d = TPL()
    d.sections[4].slots = Array.from({ length: LIMITS.slots - 1 }, (_, i) => ({ id: `s${i}`, label: `S${i}`, width: 'half' }))
    expect(duplicateItem(d, 'slots', 's0').error).toBe('slots')
    const f = TPL()
    f.sections[1].fields = Array.from({ length: LIMITS.fieldsPerSection }, (_, i) => ({ id: `x${i}`, label: `X${i}`, type: 'number' }))
    expect(duplicateItem(f, 'fields', 'x0').error).toBe('fields')
  })
})

describe('özet cümlesi başvurusu', () => {
  it('kimlikleri yeniden yazar, seçimli gövdeyi korur, çözülemeyende null', () => {
    const map = new Map([['had', 'h2'], ['rate', 'r2']])
    const fn = (id) => map.get(id) ?? (id === 'total' ? id : null)
    expect(rewriteLine('{f:had?Oldu.|Olmadı.} Oran {d:rate}, toplam {f:total}.', fn)).toBe('{f:h2?Oldu.|Olmadı.} Oran {d:r2}, toplam {f:total}.')
    expect(rewriteLine('Hedef {t:rate} / {dt:rate}', fn)).toBe('Hedef {t:r2} / {dt:r2}')
    expect(rewriteLine('Bilinmeyen {f:yok}', fn)).toBeNull()
    expect(rewriteLine('Başvurusuz cümle.', fn)).toBe('Başvurusuz cümle.')
  })
})

describe('başka kanaldan bölüm alma', () => {
  const SRC = () => ({
    lang: 'tr',
    sections: [
      { id: 'sum', kind: 'summary', title: 'Özet', lines: ['Toplam {f:total}.', 'Kayıp {f:lost}.', 'Düz cümle.'], tiles: ['total', 'lost'] },
      {
        id: 'm1', kind: 'metrics', title: 'Kaynak veriler', host: 'sum', fields: [
          { id: 'total', label: 'Toplam işlem', type: 'number' },
          { id: 'q', label: 'Kesinti var mı?', type: 'yesno' },
          { id: 'qn', label: 'Kesinti adedi', type: 'number', skip_if_no: 'q' },
          { id: 'rx', label: 'Oran', type: 'percent', calc: { kind: 'ratio', num: 'qn', den: 'total' } },
          { id: 'ry', label: 'Dış oran', type: 'percent', calc: { kind: 'ratio', num: 'errs', den: 'lost' } },
          { id: 'sk', label: 'Dış bağlı', type: 'number', skip_if_no: 'ext' },
        ],
      },
      { id: 'iss', kind: 'issues', title: 'Konular', ratio_of: 'errs' },
      { id: 'iss2', kind: 'issues', title: 'Konular 2', ratio_of: 'nope' },
      { id: 'tr', kind: 'trend', title: 'Trend', series: ['total', 'nope'] },
      { id: 'mx', kind: 'metrics', title: 'Kaynak hatalar', fields: [{ id: 'errs', label: 'Hatalar', type: 'number' }] },
    ],
  })

  it('içerideki bağlar yeni kimliklere, kimlikler çakışmaz', () => {
    const d = TPL()
    const r = importSection(d, SRC(), 'm1', det())
    expect(r.error).toBeUndefined()
    const copy = r.draft.sections[r.draft.sections.length - 1]
    expect(copy.id).toBe(r.id)
    expect(copy.title).toBe('Kaynak veriler')
    const used = new Set(d.sections.flatMap((s) => [s.id, ...(s.fields || []).map((f) => f.id)]))
    copy.fields.forEach((f) => expect(used.has(f.id)).toBe(false))
    const [total, q, qn, rx, ry, sk] = copy.fields
    expect(qn.skip_if_no).toBe(q.id)
    expect(rx.calc).toEqual({ kind: 'ratio', num: qn.id, den: total.id })
    // "errs" hedef şablonda var ama "lost" yok → hesap düşer
    expect(ry.calc).toBeUndefined()
    expect(sk.skip_if_no).toBeUndefined()
    // Gömülme: hedefte "sum" özet bölümü yok → düşer
    expect(copy.host).toBeUndefined()
    expect(r.dropped).toEqual(expect.arrayContaining([
      expect.objectContaining({ kind: 'calc', owner: 'Dış oran', ref: 'lost' }),
      expect.objectContaining({ kind: 'skip', owner: 'Dış bağlı', ref: 'ext' }),
      expect.objectContaining({ kind: 'host', ref: 'sum', refLabel: 'Özet' }),
    ]))
    expect(r.langDiffers).toBe(false)
  })

  it('dışarıya başvuru aynı kimlik + aynı türde hedef varsa korunur', () => {
    const r = importSection(TPL(), SRC(), 'iss', det())
    const copy = r.draft.sections[r.draft.sections.length - 1]
    expect(copy.ratio_of).toBe('errs')
    expect(r.relinked).toEqual([expect.objectContaining({ kind: 'ratio', ref: 'errs', label: 'Hata adedi' })])
    expect(r.dropped).toEqual([])
    const r2 = importSection(TPL(), SRC(), 'iss2', det())
    expect(r2.draft.sections.at(-1).ratio_of).toBeUndefined()
    expect(r2.dropped[0]).toMatchObject({ kind: 'ratio', ref: 'nope' })
  })

  it('özet: çözülemeyen cümle ve kutucuk düşer, çözülen kalır', () => {
    const r = importSection(TPL(), SRC(), 'sum', det())
    const copy = r.draft.sections.at(-1)
    expect(copy.lines).toEqual(['Toplam {f:total}.', 'Düz cümle.'])
    expect(copy.tiles).toEqual(['total'])
    expect(r.dropped.map((x) => x.kind).sort()).toEqual(['line', 'tile'])
    expect(r.dropped.find((x) => x.kind === 'line').text).toBe('Kayıp {f:lost}.')
  })

  it('tür farkı bağı düşürür; evet/hayır olmayan hedefe "Hayır\'da sorma" bağlanmaz', () => {
    const d = TPL()
    d.sections[1].fields.push({ id: 'ext', label: 'Ext sayı', type: 'number' })
    const r = importSection(d, SRC(), 'm1', det())
    expect(r.draft.sections.at(-1).fields[5].skip_if_no).toBeUndefined()
    const src = SRC()
    src.sections.at(-1).fields[0].type = 'text'
    const r2 = importSection(TPL(), src, 'iss', det())
    expect(r2.draft.sections.at(-1).ratio_of).toBeUndefined()
  })

  it('trend dizisinden yalnız bulunamayan düşer; dil farkı bildirilir', () => {
    const r = importSection(TPL(), { ...SRC(), lang: 'en' }, 'tr', det())
    expect(r.draft.sections.at(-1).series).toEqual(['total'])
    expect(r.langDiffers).toBe(true)
  })

  // İnceleme 2026-12-25: bağlar sunucunun kurallarına uymalı — uymayan bağ kopyalanmaz, düşer
  const withSrc = (sections) => ({ lang: 'tr', sections })
  const lastFields = (r) => r.draft.sections.at(-1).fields

  it('"Hayır\'da sorma" zincirlenmez: kendi bağı olan evet/hayır alanına bağlanmaz', () => {
    const src = withSrc([
      { id: 'a', kind: 'metrics', title: 'A', fields: [{ id: 'ext', label: 'Ext', type: 'yesno' }] },
      { id: 'b', kind: 'metrics', title: 'B', fields: [{ id: 'sk', label: 'Bağlı', type: 'number', skip_if_no: 'ext' }] },
    ])
    const d = TPL()
    d.sections[1].fields.push({ id: 'ext', label: 'Ext soru', type: 'yesno', skip_if_no: 'had' })
    const r = importSection(d, src, 'b', det())
    expect(lastFields(r)[0].skip_if_no).toBeUndefined()
    expect(r.dropped).toEqual([expect.objectContaining({ kind: 'skip', ref: 'ext' })])
    // Bağsız evet/hayır hedefe bağlanır
    const ok = TPL()
    ok.sections[1].fields.push({ id: 'ext', label: 'Ext soru', type: 'yesno' })
    const r2 = importSection(ok, src, 'b', det())
    expect(lastFields(r2)[0].skip_if_no).toBe('ext')
    expect(r2.relinked).toEqual([expect.objectContaining({ kind: 'skip', ref: 'ext' })])
  })

  it('hesap bağı: değişim hesapsız sayıya, oran konulardan toplanan sayıya da, karşılaştırma hedefli yüzdeye', () => {
    const src = withSrc([
      {
        id: 'a', kind: 'metrics', title: 'A', fields: [
          { id: 'errs', label: 'Hata', type: 'number' },
          { id: 'rate', label: 'Oran', type: 'percent', target: 1, better: 'lower' },
        ],
      },
      {
        id: 'b', kind: 'metrics', title: 'B', fields: [
          { id: 'chg', label: 'Değişim', type: 'percent', calc: { kind: 'change', of: 'errs' } },
          { id: 'rt', label: 'Pay', type: 'percent', calc: { kind: 'ratio', num: 'errs', den: 'errs' } },
          { id: 'cmp', label: 'Hedefte mi', type: 'yesno', calc: { kind: 'compare', of: 'rate' } },
        ],
      },
    ])
    // Hedefte "errs" konulardan toplanır, "rate" hedefsiz → değişim ve karşılaştırma düşer, oran kalır
    const d = TPL()
    d.sections[1].fields[1] = { id: 'errs', label: 'Hata adedi', type: 'number', calc: { kind: 'issue_sum' } }
    d.sections[2].fields[0] = { id: 'rate', label: 'Hata oranı', type: 'percent' }
    const r = importSection(d, src, 'b', det())
    const [chg, rt, cmp] = lastFields(r)
    expect(chg.calc).toBeUndefined()
    expect(rt.calc).toEqual({ kind: 'ratio', num: 'errs', den: 'errs' })
    expect(cmp.calc).toBeUndefined()
    expect(r.dropped.map((x) => `${x.kind}:${x.ref}`).sort()).toEqual(['calc:errs', 'calc:rate'])
    // Hesaplı sayıya oran da bağlanmaz (yalnız konulardan toplam istisna)
    const d2 = TPL()
    d2.sections[1].fields[1] = { id: 'errs', label: 'Hata adedi', type: 'number', calc: { kind: 'change', of: 'total' } }
    expect(lastFields(importSection(d2, src, 'b', det()))[1].calc).toBeUndefined()
    // Hesapsız sayı + hedefli yüzde → üçü de bağlanır; yönü "yok" olan hedefli yüzdeye karşılaştırma bağlanmaz
    const d3 = TPL()
    d3.sections[2].fields[0] = { id: 'rate', label: 'Hata oranı', type: 'percent', target: 2, better: 'lower' }
    const r3 = importSection(d3, src, 'b', det())
    expect(lastFields(r3).map((f) => f.calc?.kind)).toEqual(['change', 'ratio', 'compare'])
    const d4 = TPL()
    d4.sections[2].fields[0] = { id: 'rate', label: 'Hata oranı', type: 'percent', target: 2, better: 'none' }
    expect(lastFields(importSection(d4, src, 'b', det()))[2].calc).toBeUndefined()
  })

  it('özet cümlesi ve kutucuk: seçim evet/hayırda, hedef hedefli yüzdede, uzun açıklama ve metin kutucuğu düşer', () => {
    const src = withSrc([
      {
        id: 'a', kind: 'metrics', title: 'A', fields: [
          { id: 'total', label: 'Toplam', type: 'number' },
          { id: 'rate', label: 'Oran', type: 'percent', target: 1 },
          { id: 'note', label: 'Not', type: 'textarea' },
          { id: 'kod', label: 'Kod', type: 'text' },
        ],
      },
      {
        id: 'sum', kind: 'summary', title: 'Özet', lines: [
          'Seçim {f:total?var|yok}.', 'Hedef {t:rate}.', 'Uzaklık {dt:rate}.', 'Not {f:note}.', 'Fark {d:kod}.', 'Toplam {f:total}.',
        ], tiles: ['total', 'kod'],
      },
    ])
    const d = TPL()
    d.sections[1].fields.push({ id: 'note', label: 'Not', type: 'textarea' }, { id: 'kod', label: 'Kod', type: 'text' })
    d.sections[2].fields[0] = { id: 'rate', label: 'Hata oranı', type: 'percent' }
    const r = importSection(d, src, 'sum', det())
    const copy = r.draft.sections.at(-1)
    expect(copy.lines).toEqual(['Toplam {f:total}.'])
    expect(copy.tiles).toEqual(['total'])
    // Hedefli yüzdede hedef cümleleri kalır
    const d2 = TPL()
    d2.sections[2].fields[0] = { id: 'rate', label: 'Hata oranı', type: 'percent', target: 3 }
    expect(importSection(d2, src, 'sum', det()).draft.sections.at(-1).lines).toEqual(['Hedef {t:rate}.', 'Uzaklık {dt:rate}.', 'Toplam {f:total}.'])
  })

  it('kaynak şablonda olmayan alana başvuru aynı kimlikli hedef alana bağlanmaz', () => {
    const src = withSrc([
      { id: 'sum', kind: 'summary', title: 'Özet', lines: ['Hata {f:errs}.'], tiles: ['errs'] },
      { id: 'tr', kind: 'trend', title: 'Trend', series: ['errs'] },
    ])
    const r = importSection(TPL(), src, 'sum', det())
    expect(r.draft.sections.at(-1).lines).toEqual([])
    expect(r.draft.sections.at(-1).tiles).toEqual([])
    expect(r.relinked).toEqual([])
    expect(importSection(TPL(), src, 'tr', det()).draft.sections.at(-1).series).toEqual([])
  })

  it('sınırlar ve eksik bölüm', () => {
    expect(importSection(TPL(), SRC(), 'yok').error).toBe('missing')
    const many = TPL()
    while (many.sections.length < LIMITS.sections) many.sections.push({ id: `t${many.sections.length}`, kind: 'text', title: 'T', text: '' })
    expect(importSection(many, SRC(), 'm1').error).toBe('sections')
    const src = { sections: [{ id: 'i', kind: 'images', title: 'I', slots: Array.from({ length: 38 }, (_, i) => ({ id: `z${i}`, label: 'Z', width: 'half' })) }] }
    expect(importSection(TPL(), src, 'i').error).toBe('slots')
  })
})

describe('sunucu sınırı', () => {
  it('istemci JSON sınırı sunucunun MAX_JSON_CHARS değeriyle aynı', () => {
    const src = readJavaMain('service/techerror/TechErrorTemplate.java')
    const m = src.match(/MAX_JSON_CHARS\s*=\s*(\d+)\s*\*\s*(\d+)/)
    expect(Number(m[1]) * Number(m[2])).toBe(TEMPLATE_MAX_CHARS)
  })
})
