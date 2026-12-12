import { describe, it, expect } from 'vitest'
import {
  CATEGORIES, CLIENT_CATALOG, COMPILED_AT, HELLO, SUPPORT, catalogProblems, filterCatalog, foldText,
} from '../components/pqc/compat/clientCompatCatalog.js'

/**
 * Kuantum geçişi paket G2 — eski istemci uyumluluk kataloğu kapısı: hiçbir girdide kaynaksız sürüm numarası / yıl
 * yok, kodlar listeden, iki dil dolu, arama Türkçe katlamalı.
 */
describe('clientCompatCatalog', () => {
  it('katalog geçerli: kaynaksız sürüm / yıl yok, kodlar ve iki dil tam', () => {
    expect(catalogProblems()).toEqual([])
    expect(CLIENT_CATALOG.length).toBeGreaterThanOrEqual(10)
    expect(/^\d{4}-\d{2}-\d{2}$/.test(COMPILED_AT)).toBe(true)
    // Her kategoriden en az bir girdi.
    for (const c of CATEGORIES) expect(CLIENT_CATALOG.some((e) => e.category === c), c).toBe(true)
  })

  it('kapı ısırır: kaynaksız sürüm, yıl, bilinmeyen kod, eksik dil yakalanır', () => {
    const base = { id: 'x', category: 'browser', tls13: 'current', pq: 'version', hello: 'sends',
      name: { tr: 'X', en: 'X' }, note: { tr: 'Not', en: 'Note' } }
    expect(catalogProblems([base])).toEqual([])
    expect(catalogProblems([{ ...base, note: { tr: 'Sürüm 3.5 ile gelir', en: 'Note' } }])).toEqual(['x: version without source (tr)'])
    expect(catalogProblems([{ ...base, note: { tr: 'Not', en: 'Since 2025 on by default' } }])).toEqual(['x: version without source (en)'])
    expect(catalogProblems([{ ...base, note: { tr: 'Not', en: 'From v131' } }])).toEqual(['x: version without source (en)'])
    // Kaynak gösterilirse sürüm yazılabilir; Chrome kuralı günü ve "TLS 1.3" sürüm sayılmaz.
    expect(catalogProblems([{ ...base, note: { tr: 'Sürüm 3.5', en: 'Version 3.5' }, sources: ['https://example.com/notes'] }])).toEqual([])
    expect(catalogProblems([{ ...base, note: { tr: 'TLS 1.3 ve 15 Mart 2027 kuralı', en: 'TLS 1.2 and the 15 March 2027 rule' } }])).toEqual([])
    expect(catalogProblems([{ ...base, pq: 'maybe', hello: 'x', category: 'car' }]))
      .toEqual(['x: category', 'x: pq', 'x: hello'])
    expect(catalogProblems([{ ...base, name: { tr: 'X' } }, { ...base }])).toEqual(['x: text en', 'x: id'])
  })

  it('her girdinin kodları tanımlı listelerden', () => {
    for (const e of CLIENT_CATALOG) {
      expect(SUPPORT).toContain(e.tls13)
      expect(SUPPORT).toContain(e.pq)
      expect(HELLO).toContain(e.hello)
    }
  })

  it('arama ad ve notta, iki dilde, Türkçe katlamayla; kategori süzgeci', () => {
    expect(foldText('İnternet IŞIK')).toBe('internet isik')
    const mb = filterCatalog(CLIENT_CATALOG, { q: 'GUVENLIK DUVARI' })
    expect(mb.map((e) => e.id)).toContain('middlebox')
    expect(filterCatalog(CLIENT_CATALOG, { q: 'firewall' }).map((e) => e.id)).toContain('middlebox')
    const browsers = filterCatalog(CLIENT_CATALOG, { category: 'browser' })
    expect(browsers.length).toBeGreaterThan(0)
    expect(browsers.every((e) => e.category === 'browser')).toBe(true)
    expect(filterCatalog(CLIENT_CATALOG, { q: 'zzzz-yok' })).toEqual([])
  })
})
