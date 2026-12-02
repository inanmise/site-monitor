import { describe, it, expect, vi } from 'vitest'
import { insertMarkdown, reportImageIds, stripForeignImages } from '../components/weekly/weeklyCarry.js'
import {
  eagerLoadForPrint, imageUsage, imageUsageFromIds, installPrintEagerImages, referencedImageIds,
} from '../components/weekly/weeklyImages.js'
import { cellText, factsToMarkdown, readFacts, FACT_COLUMNS } from '../components/weekly/weeklyFacts.js'

/**
 * Haftalık raporlar — ön yüz inceleme düzeltmeleri (2026-11-26), saf modüller:
 *  - L7  insertMarkdown nereye eklendiğini söyler ('caret' | 'end' | null),
 *  - M2  geçen haftanın notundaki BAŞKA raporun görselleri çıkarılır (yerine metin), kendi görselleri kalır,
 *  - L4  görsel kullanımı kimlik kümelerinden (kayıtlı içerik bir kez, canlı içerik durulunca),
 *  - V1  yazdırmadan önce tembel görseller hemen yüklenir,
 *  - L5  bilinmeyen önem / durum / seviye / alarm türü kodu tabloya ham yazılmaz ("Diğer"),
 *  - sunucu `hidden: true` → "yetki yok" (kayıt yok DEĞİL).
 */
const IMG = (id, alt = 'g') => `![${alt}](/api/weekly-reports/images/${id})`

describe('insertMarkdown — L7 eklenen yer', () => {
  it('geçerli imleç → caret; imleç yok / geçersiz → end; boş blok → null (değer aynı)', () => {
    expect(insertMarkdown('ab', 'X', { start: 1, end: 1 })).toMatchObject({ value: 'a\n\nX\n\nb', at: 'caret' })
    expect(insertMarkdown('ab', 'X', null)).toMatchObject({ value: 'ab\n\nX\n', at: 'end' })
    expect(insertMarkdown('ab', 'X', { start: 99, end: 99 }).at).toBe('end')         // metin kısaldı: sona
    expect(insertMarkdown('ab', '\n\n', { start: 1, end: 1 })).toEqual({ value: 'ab', caret: { start: 1, end: 1 }, at: null })
  })
})

describe('stripForeignImages — M2', () => {
  it('başka raporun görseli yerine metin; bu raporun görseli kalır; sayı döner', () => {
    const md = `Önce ${IMG(812, 'Eski grafik')} orta ${IMG(5, 'Kendi')} son ${IMG(9)}`
    const r = stripForeignImages(md, new Set([5]), (alt) => `[yok: ${alt}]`)
    expect(r.removed).toBe(2)
    expect(r.text).toBe(`Önce [yok: Eski grafik] orta ${IMG(5, 'Kendi')} son [yok: g]`)
    expect(r.text).not.toContain('images/812')
    expect(r.text).not.toContain('images/9')
  })

  it('kendi görsel listesi bilinmiyorsa (null) HER rapor görseli çıkarılır; başka adresteki görsele dokunulmaz', () => {
    const md = `${IMG(5)} ![logo](https://ornek.com.tr/logo.png)`
    const r = stripForeignImages(md, null, () => '[x]')
    expect(r).toEqual({ text: '[x] ![logo](https://ornek.com.tr/logo.png)', removed: 1 })
  })

  it('görsel yoksa aynı metin; yer tutucu yoksa boş; tam adresli bağlantı da yakalanır', () => {
    expect(stripForeignImages('düz metin', new Set(), () => 'x')).toEqual({ text: 'düz metin', removed: 0 })
    expect(stripForeignImages(`a${IMG(3)}b`, new Set()).text).toBe('ab')
    const full = '![a](https://sm.ornek.com.tr/api/weekly-reports/images/44)'
    expect(stripForeignImages(full, new Set([1]), () => 'X')).toEqual({ text: 'X', removed: 1 })
  })

  it('bozuk / kapanmamış sözdizimi bozulmaz; çok uzun girdi sınırlı sürede taranır', () => {
    expect(stripForeignImages('![a](/api/weekly-reports/images/5', new Set(), () => 'X').removed).toBe(0)
    expect(stripForeignImages('![a\nb](/api/weekly-reports/images/5)', new Set(), () => 'X').removed).toBe(0)
    const big = `${'![x]('.repeat(20000)}/api/weekly-reports/images/1`
    const t0 = Date.now()
    stripForeignImages(big, new Set(), () => 'X')
    expect(Date.now() - t0).toBeLessThan(2000)
  })

  it('reportImageIds: liste → kimlik kümesi; liste değilse null', () => {
    expect([...reportImageIds([{ id: 5 }, { id: '7' }, { id: null }, { id: '' }, { id: 0 }, { id: 'x' }, null])]).toEqual([5, 7])
    expect(reportImageIds(undefined)).toBeNull()
  })
})

describe('görsel kullanımı — L4', () => {
  const images = [{ id: 1 }, { id: 2 }, { id: 3 }]
  it('kimlik kümelerinden hesap = içerikten hesap (aynı sonuç)', () => {
    const content = { item1: { notes_md: IMG(1) } }
    const saved = JSON.stringify({ item1: { notes_md: IMG(3) } })
    expect(imageUsageFromIds(images, referencedImageIds(content), referencedImageIds(saved)))
      .toEqual(imageUsage(images, content, saved))
  })
  it('kayıtlı içerik bilinmiyorsa (null) hepsi kullanılıyor sayılır; canlı küme yoksa boş sayılır', () => {
    const rows = imageUsageFromIds(images, null, null)
    expect(rows.every((r) => r.used && !r.deletable)).toBe(true)
  })
})

describe('yazdırma — V1', () => {
  it('işaretli tembel görseller hemen yüklenir; işaretsiz olana dokunulmaz', () => {
    const doc = document.implementation.createHTMLDocument('x')
    doc.body.innerHTML = '<img data-wr-print-eager="" loading="lazy" src="a"><img loading="lazy" src="b"><img data-wr-print-eager="" loading="eager" src="c">'
    expect(eagerLoadForPrint(doc)).toBe(1)
    const [a, b, c] = doc.querySelectorAll('img')
    expect(a.getAttribute('loading')).toBe('eager')
    expect(b.getAttribute('loading')).toBe('lazy')
    expect(c.getAttribute('loading')).toBe('eager')
  })

  it('dinleyici pencere başına bir kez kurulur; beforeprint işaretli görselleri yükletir', () => {
    const doc = document.implementation.createHTMLDocument('x')
    doc.body.innerHTML = '<img data-wr-print-eager="" loading="lazy" src="a">'
    const listeners = {}
    const win = { document: doc, addEventListener: vi.fn((ev, fn) => { listeners[ev] = fn }) }
    expect(installPrintEagerImages(win)).toBe(true)
    expect(installPrintEagerImages(win)).toBe(false)
    expect(win.addEventListener).toHaveBeenCalledTimes(1)
    listeners.beforeprint()
    expect(doc.querySelector('img').getAttribute('loading')).toBe('eager')
    expect(installPrintEagerImages(null)).toBe(false)
  })
})

describe('Sistemden ekle — L5 bilinmeyen kod, gizli tür', () => {
  const t = (k, ...a) => (a.length ? `${k}(${a.join(',')})` : k)
  const col = (kind, id) => FACT_COLUMNS[kind].find((c) => c.id === id)

  it('bilinmeyen önem / durum / postmortem / seviye / alarm türü → "Diğer" (ham kod değil); boş → boş hücre', () => {
    expect(cellText(col('incidents', 'severity'), { severity: 'BLOCKER' }, t)).toBe('wr.facts.other')
    expect(cellText(col('incidents', 'severity'), { severity: 'high' }, t)).toBe('inc.sevHIGH')
    expect(cellText(col('incidents', 'severity'), { severity: '' }, t)).toBe('')
    expect(cellText(col('incidents', 'status'), { status: 'YENI_DURUM' }, t)).toBe('wr.facts.other')
    expect(cellText(col('incidents', 'postmortem'), { postmortem_status: 'ARCHIVED' }, t)).toBe('wr.facts.other')
    const typeCol = col('outages', 'type')
    expect(cellText(typeCol, { alert_type: 'YENI_ALARM_TURU' }, t)).toBe('wr.facts.other')
    const levelCol = Object.values(FACT_COLUMNS).flat().find((c) => c.fmt === 'level')
    if (levelCol) expect(cellText(levelCol, { [levelCol.keys[0]]: 'EMERGENCY' }, t)).toBe('wr.facts.other')
  })

  it('Markdown tablosuna ham kod girmez', () => {
    const md = factsToMarkdown('incidents', [{ id: 1, title: 'Ödeme', severity: 'BLOCKER', status: 'YENI_DURUM' }], t, 'W47')
    expect(md).not.toContain('BLOCKER')
    expect(md).not.toContain('YENI_DURUM')
    expect(md).toContain('wr.facts.other')
  })

  it('sunucu `hidden: true` → gizli (satırsız); biçimi tanınmayan yanıt yine null (okunamadı)', () => {
    expect(readFacts({ kind: 'incidents', hidden: true, reason: 'permission' })).toEqual({
      rows: [], truncated: false, partial: false, hidden: true, reason: 'permission',
    })
    expect(readFacts({ rows: 'bozuk' })).toBeNull()
    expect(readFacts({ rows: [] }).hidden).toBeUndefined()
  })
})
