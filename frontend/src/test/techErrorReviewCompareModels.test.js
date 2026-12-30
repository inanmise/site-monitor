import { describe, it, expect, beforeEach } from 'vitest'
import {
  COMPARE_TABLE_MIN_PX, COMPARE_TYPES, buildCompareRows, hasComparableFields, previousState, rowTone,
} from '../components/techerror/compare/compareModel.js'
import {
  ORPHAN_SECTION, approvalFingerprint, draftCount, isDraft, isOpen, newestAuthor, noteFieldLabel, noteSectionOptions,
  noteTargetSection, notesBySection, openSectionIds, reviewForbidden, reviewUnsupported, sectionAuthorKeys, sectionTitleOf,
} from '../components/techerror/review/reviewModel.js'
import {
  PREVIEW_MAX_ROWS, PREVIEW_MIN_PX, PREVIEW_STORAGE_KEY, buildPreview, hasPreviewable, previewAvailable, readPreviewPref,
  writePreviewPref,
} from '../components/techerror/preview/previewModel.js'
import { PERSONAL_PREFIXES } from '../utils/personalStorage.js'

// Karşılaştırma ve gözden geçirme (B, 2026-12-25) — üç saf model: "Geçen ay | Bu ay" satırları, PO notları / son
// değiştiren anahtarları ve canlı önizleme. Bileşen testleri TechErrorReviewCompare.test.jsx.

const TPL = {
  lang: 'tr',
  sections: [
    { id: 'sum', kind: 'summary', title: '{kanal} özeti', lines: [] },
    { id: 'hosted', kind: 'metrics', title: 'Gömülü', host: 'sum', fields: [
      { id: 'unmapped', label: 'Map yapılmamış', type: 'number' },
    ] },
    { id: 'figs', kind: 'metrics', title: 'Veriler', fields: [
      { id: 'total-tx', label: 'Toplam işlem', type: 'number' },
      { id: 'error-count', label: 'Hata adedi', type: 'number', better: 'lower' },
      { id: 'sla', label: 'SLA', type: 'percent', better: 'higher' },
      { id: 'had-outage', label: 'Kesinti oldu mu?', type: 'yesno' },
      { id: 'outage-errors', label: 'Kesinti kaynaklı', type: 'number', skip_if_no: 'had-outage' },
      { id: 'note', label: 'Not', type: 'textarea' },
      { id: 'short', label: 'Kısa', type: 'text' },
    ] },
    { id: 'rates', kind: 'metrics', title: 'Oranlar', fields: [
      { id: 'error-rate', label: 'Hata oranı', type: 'percent', calc: { kind: 'ratio', num: 'error-count', den: 'total-tx' } },
    ] },
    { id: 'txt', kind: 'text', title: 'Açıklama', text: '{kanal} hakkında' },
    { id: 'tbl', kind: 'table', title: 'Tablo', columns: [{ id: 'c1', type: 'number' }, { id: 'c2', type: 'text' }],
      rows: [{ id: 'g', group: true, label: 'Grup' }, { id: 'r1', label: 'R1' }, { id: 'r2', label: 'R2' }] },
    { id: 'imgs', kind: 'images', title: 'Görseller', slots: [{ id: 'a', label: 'Grafik A' }, { id: 'b', label: 'Grafik B' }] },
    { id: 'iss', kind: 'issues', title: 'Konular', item_title: '{konu}', customers_label: 'Müşteri', errors_label: 'Hata' },
  ],
}

describe('compareModel', () => {
  it('sabitler', () => {
    expect(COMPARE_TYPES).toEqual(['number', 'percent', 'yesno'])
    expect(COMPARE_TABLE_MIN_PX).toBe(640)
  })

  it('önceki rapor durumu: alan yok = bilinmiyor, null = yok, nesne = karşılaştırılabilir', () => {
    expect(previousState(null)).toBe('unknown')
    expect(previousState({})).toBe('unknown')
    expect(previousState({ previous: null })).toBe('none')
    expect(previousState({ previous: 'x' })).toBe('unknown')
    expect(previousState({ previous: { fields: {} } })).toBe('ok')
  })

  it('ton yalnız yön tanımlıysa iyi / kötü; düz ya da yönsüz nötr', () => {
    const lower = { type: 'number', better: 'lower' }
    expect(rowTone(lower, { dir: 'down' })).toBe('better')
    expect(rowTone(lower, { dir: 'up' })).toBe('worse')
    expect(rowTone({ type: 'percent', better: 'higher' }, { dir: 'up' })).toBe('better')
    expect(rowTone({ type: 'percent' }, { dir: 'up' })).toBe('worse')           // yüzde varsayılanı lower
    expect(rowTone({ type: 'number' }, { dir: 'up' })).toBe('neutral')          // sayı varsayılanı yön yok
    expect(rowTone(lower, { dir: 'flat' })).toBe('neutral')
    expect(rowTone(lower, null)).toBe('neutral')
  })

  it('satırlar: gösterge bölümleri gruplar, metin alanları yok, gömülü bölüm de kendi başlığıyla', () => {
    const values = { fields: { 'total-tx': 1100, 'error-count': 90, sla: 99.9, 'had-outage': true, 'outage-errors': 5, unmapped: 3,
      'error-rate': 8.18 } }
    const previous = { fields: { 'total-tx': 1000, 'error-count': 100, sla: 99.5, 'had-outage': false, unmapped: 3, 'error-rate': 10 } }
    const m = buildCompareRows(TPL, values, previous, 'tr', (x) => x.replace('{kanal}', 'Mobil'))
    expect(m.groups.map((g) => g.id)).toEqual(['hosted', 'figs', 'rates'])
    const figs = m.groups.find((g) => g.id === 'figs')
    expect(figs.rows.map((r) => r.id)).toEqual(['total-tx', 'error-count', 'sla', 'had-outage', 'outage-errors'])
    const byId = Object.fromEntries(m.groups.flatMap((g) => g.rows).map((r) => [r.id, r]))
    expect(byId['total-tx'].tone).toBe('neutral')
    expect(byId['total-tx'].delta.dir).toBe('up')
    expect(byId['error-count'].tone).toBe('better')
    expect(byId.sla.tone).toBe('better')
    expect(byId.sla.delta.text).toContain('puan')
    expect(byId['had-outage'].changed).toBe(true)
    expect(byId['had-outage'].tone).toBe('neutral')
    // Geçen ay "Hayır" → kesinti kaynaklı alan geçen ay MUAF; fark yok
    expect(byId['outage-errors'].prevExempt).toBe(true)
    expect(byId['outage-errors'].delta).toBeNull()
    expect(byId.unmapped.changed).toBe(false)
    expect(byId.unmapped.delta.dir).toBe('flat')
    expect(byId['error-rate'].computed).toBe(true)
    expect(byId['error-rate'].tone).toBe('better')
    expect(m.counts).toEqual({ rows: 7, better: 3, worse: 0, changed: 5, missingPrev: 0 })
  })

  it('bir taraf boşsa fark ve ton yok, geçen ayda olmayan sayılır', () => {
    const m = buildCompareRows(TPL, { fields: { 'total-tx': 5, 'error-count': '' } }, { fields: {} }, 'tr')
    const rows = m.groups.flatMap((g) => g.rows)
    expect(rows.every((r) => r.tone === 'neutral' && r.delta == null)).toBe(true)
    expect(rows.find((r) => r.id === 'error-count').cur).toBeNull()
    expect(m.counts.missingPrev).toBe(rows.length)
    expect(m.counts.changed).toBe(0)
  })

  it('bu ay muaf alanın geçen ay boşluğu eksik sayılmaz (inceleme 2026-12-25)', () => {
    // Bu ay "Dönemde kesinti oldu mu?" = Hayır → kesinti kaynaklı alan bu ay MUAF; geçen ay değeri yok
    const m = buildCompareRows(TPL, { fields: { 'had-outage': false, 'total-tx': 5 } }, { fields: {} }, 'tr')
    const rows = m.groups.flatMap((g) => g.rows)
    const oe = rows.find((r) => r.id === 'outage-errors')
    expect(oe.curExempt).toBe(true)
    expect(oe.prevExempt).toBe(false)
    expect(oe.tone).toBe('neutral')
    expect(m.counts.missingPrev).toBe(rows.length - 1)
  })

  it('kısaltma birimi taşınır, karşılaştırılabilir alan denetimi', () => {
    const m = buildCompareRows(TPL, { fields: { 'total-tx': 4.4e9 }, units: { 'total-tx': 9 } },
      { fields: { 'total-tx': 4e9 }, units: { 'total-tx': 9 } }, 'tr')
    const r = m.groups.flatMap((g) => g.rows).find((x) => x.id === 'total-tx')
    expect(r.curUnit).toBe(9)
    expect(r.prevUnit).toBe(9)
    expect(r.delta.text.startsWith('+')).toBe(true)
    expect(hasComparableFields(TPL)).toBe(true)
    expect(hasComparableFields({ sections: [{ id: 't', kind: 'text' }] })).toBe(false)
    expect(hasComparableFields(null)).toBe(false)
  })
})

describe('reviewModel', () => {
  it('bölüm düzeyi yazar anahtarları sunucunun authorKey biçiminde', () => {
    const m = sectionAuthorKeys(TPL)
    expect(m.get('sum')).toEqual(['s:sum'])
    expect(m.get('txt')).toEqual(['x:txt'])
    expect(m.get('tbl')).toEqual(['t:tbl'])
    expect(m.get('imgs')).toEqual(['img:a', 'img:b'])
    expect(m.has('figs')).toBe(false)       // alan düzeyinde
    expect(m.has('iss')).toBe(false)        // konu düzeyinde
  })

  it('en yeni yazar; zamanı okunamayan atlanır; bölgesiz zaman UTC sayılır', () => {
    const keys = {
      'img:a': { at: '2026-12-25T08:00:00', by_name: 'A' },
      'img:b': { at: '2026-12-25T09:00:00Z', by_name: 'B' },
      'img:c': { at: 'bozuk', by_name: 'C' },
    }
    expect(newestAuthor(keys, ['img:a', 'img:b', 'img:c']).by_name).toBe('B')
    expect(newestAuthor(keys, ['img:c'])).toBeNull()
    expect(newestAuthor(null, ['img:a'])).toBeNull()
    expect(newestAuthor(keys, [])).toBeNull()
  })

  it('not hedefi: gömülü bölüm → özet kartı, şablonda olmayan → yetim', () => {
    expect(noteTargetSection(TPL, 'hosted')).toBe('sum')
    expect(noteTargetSection(TPL, 'figs')).toBe('figs')
    expect(noteTargetSection(TPL, 'gone')).toBe(ORPHAN_SECTION)
  })

  it('açık / taslak / çözülmüş ayrımı ve bölümlere dağıtım (en eski önce)', () => {
    const notes = [
      { id: 3, section_id: 'figs', submitted_at: 't', note: 'üç' },
      { id: 1, section_id: 'figs', submitted_at: 't', note: 'bir' },
      { id: 2, section_id: 'figs', submitted_at: 't', resolved_at: 'r', note: 'çözüldü' },
      { id: 4, section_id: 'hosted', draft: true, note: 'taslak' },
      { id: 5, section_id: 'gone', submitted_at: 't', note: 'yetim' },
    ]
    expect(isOpen(notes[0])).toBe(true)
    expect(isOpen(notes[2])).toBe(false)
    expect(isDraft(notes[3])).toBe(true)
    expect(isDraft({ submitted_at: 't' })).toBe(false)
    const by = notesBySection(notes, TPL)
    expect(by.get('figs').open.map((n) => n.id)).toEqual([1, 3])
    expect(by.get('figs').drafts).toEqual([])
    expect(by.get('sum').drafts.map((n) => n.id)).toEqual([4])
    expect(by.get(ORPHAN_SECTION).open.map((n) => n.id)).toEqual([5])
    expect(openSectionIds(by, TPL)).toEqual(['figs', ORPHAN_SECTION])
    expect(draftCount(notes)).toBe(1)
    expect(draftCount(null)).toBe(0)
    expect(notesBySection(null, TPL).size).toBe(0)
  })

  it('eski sunucu / erişim yok ayrımı ve onay parmak izi', () => {
    expect(reviewUnsupported({ status: 404 })).toBe(true)
    expect(reviewUnsupported({ status: 405 })).toBe(true)
    // 403 eski sunucu değildir: ayrı "yetkiniz yok" durumu (inceleme 2026-12-25)
    expect(reviewUnsupported({ status: 403 })).toBe(false)
    expect(reviewForbidden({ status: 403 })).toBe(true)
    expect(reviewForbidden({ status: 404 })).toBe(false)
    expect(reviewForbidden(null)).toBe(false)
    expect(reviewUnsupported({ status: 500 })).toBe(false)
    expect(reviewUnsupported(null)).toBe(false)
    expect(approvalFingerprint(null, null)).toBe('')
    const a = approvalFingerprint({ state: 'pending', requested_at: 'x', rev: 2 })
    expect(a).toBe('pending|x||2')
    expect(approvalFingerprint({ state: 'pending' }, { state: 'stale', rev: 3 })).toBe('stale|||3')
  })

  it('alan ve bölüm adları, not eklenebilecek bölümler', () => {
    const res = (x) => x.replace('{kanal}', 'Mobil')
    expect(noteFieldLabel(TPL, { section_id: 'figs', field_id: 'sla' })).toBe('SLA')
    expect(noteFieldLabel(TPL, { section_id: 'imgs', field_id: 'b' })).toBe('Grafik B')
    expect(noteFieldLabel(TPL, { section_id: 'figs', field_id: 'yok' })).toBeNull()
    expect(noteFieldLabel(TPL, { section_id: 'figs' })).toBeNull()
    expect(sectionTitleOf(TPL, 'sum', res)).toBe('Mobil özeti')
    expect(sectionTitleOf(TPL, 'gone')).toBeNull()
    const opts = noteSectionOptions(TPL, res)
    expect(opts.map((o) => o.id)).toEqual(TPL.sections.map((s) => s.id))
    expect(opts.find((o) => o.id === 'figs').fields.map((f) => f.id)).toContain('sla')
    expect(opts.find((o) => o.id === 'imgs').fields.map((f) => f.label)).toEqual(['Grafik A', 'Grafik B'])
    expect(opts.find((o) => o.id === 'txt').fields).toEqual([])
  })
})

describe('previewModel', () => {
  beforeEach(() => localStorage.clear())

  it('tercih kişisel depoda, varsayılan kapalı; eşik', () => {
    expect(PREVIEW_STORAGE_KEY).toBe('sm.te.preview')
    expect(PERSONAL_PREFIXES.some((p) => PREVIEW_STORAGE_KEY.startsWith(p))).toBe(true)
    expect(readPreviewPref()).toBe(false)
    writePreviewPref(true)
    expect(readPreviewPref()).toBe(true)
    writePreviewPref(false)
    expect(localStorage.getItem(PREVIEW_STORAGE_KEY)).toBeNull()
    expect(previewAvailable(0)).toBe(false)
    expect(previewAvailable(PREVIEW_MIN_PX - 1)).toBe(false)
    expect(previewAvailable(PREVIEW_MIN_PX)).toBe(true)
    expect(previewAvailable(NaN)).toBe(false)
  })

  it('bölümler şablon sırasıyla; gömülü gösterge atlanır, muaf ve boş not basılmaz', () => {
    const values = {
      fields: { 'total-tx': 1250, 'had-outage': false, 'outage-errors': 9, note: '   ', short: '' },
      texts: {},
      tables: { tbl: { r1: { c1: 5 }, g: { c1: 9 } } },
      issues: { iss: [{ id: 'k1', topic: 'Giriş hatası', customers: 12, errors: 1500, description: 'ayrıntı' }] },
    }
    const images = [{ id: 7, slot_id: 'a' }, { id: 8, slot_id: 'yok' }]
    const p = buildPreview({ template: TPL, values, images, channelName: 'Mobil', year: 2026, month: 11,
      resolve: (x) => x.replace('{kanal}', 'Mobil') })
    expect(p.sections.map((s) => s.id)).toEqual(['sum', 'figs', 'rates', 'txt', 'tbl', 'imgs', 'iss'])
    // Hesaplanan ama değeri olmayan oran da taslak önizlemede eksik olarak görünür (—)
    expect(p.sections.find((s) => s.id === 'rates').rows[0].empty).toBe(true)
    const figs = p.sections.find((s) => s.id === 'figs')
    expect(figs.rows.map((r) => r.id)).toEqual(['total-tx', 'error-count', 'sla', 'had-outage', 'short'])
    expect(figs.rows.find((r) => r.id === 'total-tx').value).toBe('1.250')
    expect(figs.rows.find((r) => r.id === 'error-count').empty).toBe(true)
    expect(figs.rows.find((r) => r.id === 'had-outage').value).toBe('Hayır')
    expect(figs.rows.find((r) => r.id === 'short').value).toBe('—')
    expect(p.sections.find((s) => s.id === 'txt').text).toBe('Mobil hakkında')
    expect(p.sections.find((s) => s.id === 'tbl')).toMatchObject({ filled: 1, total: 4 })
    const imgs = p.sections.find((s) => s.id === 'imgs')
    expect(imgs.images.map((x) => x.id)).toEqual(['a'])
    expect(imgs.total).toBe(2)
    expect(p.imageCount).toBe(1)
    const iss = p.sections.find((s) => s.id === 'iss')
    expect(iss.topics[0].title).toBe('Giriş hatası')
    expect(iss.topics[0].lead).toBe('Müşteri: 12 · Hata: 1.500')
    expect(iss.topics[0].description).toBe('ayrıntı')
  })

  it('elle yazılmış özet metni, boş metin bölümü atlanır, satır sınırı', () => {
    const many = { id: 'm', kind: 'metrics', title: 'Çok', fields: Array.from({ length: PREVIEW_MAX_ROWS + 3 },
      (_, i) => ({ id: `f${i}`, label: `F${i}`, type: 'number' })) }
    const tpl = { sections: [{ id: 's', kind: 'summary', title: 'Özet', lines: [] }, { id: 'x', kind: 'text', title: 'Boş', text: '' }, many] }
    const p = buildPreview({ template: tpl, values: { fields: {}, texts: { s: 'elle **metin**' } } })
    expect(p.sections.map((s) => s.id)).toEqual(['s', 'm'])
    expect(p.sections[0]).toMatchObject({ manual: true, text: 'elle **metin**', blocks: [] })
    expect(p.sections[1].rows).toHaveLength(PREVIEW_MAX_ROWS)
    expect(p.sections[1].more).toBe(3)
  })

  it('boş ya da yalnız boşluklu elle metin otomatik özet sayılır (inceleme 2026-12-25)', () => {
    const tpl = { sections: [{ id: 's', kind: 'summary', title: 'Özet', lines: ['Toplam {f:n}'] },
      { id: 'm', kind: 'metrics', title: 'Veriler', fields: [{ id: 'n', label: 'Toplam', type: 'number' }] }] }
    for (const blank of ['', '   ', '\n\t ']) {
      const p = buildPreview({ template: tpl, values: { fields: { n: 5 }, texts: { s: blank } } })
      const sum = p.sections.find((x) => x.id === 's')
      expect(sum.manual).toBe(false)
      expect(sum.text).toBe('')
      expect(sum.blocks.length).toBeGreaterThan(0)
    }
    const kept = buildPreview({ template: tpl, values: { fields: { n: 5 }, texts: { s: ' elle ' } } })
    expect(kept.sections.find((x) => x.id === 's')).toMatchObject({ manual: true, text: ' elle ', blocks: [] })
  })

  it('şablon yoksa boş; önizlenebilirlik', () => {
    expect(buildPreview({ template: null, values: {} })).toEqual({ sections: [], imageCount: 0 })
    expect(hasPreviewable(TPL)).toBe(true)
    expect(hasPreviewable({ sections: [] })).toBe(false)
    expect(hasPreviewable(null)).toBe(false)
  })
})
