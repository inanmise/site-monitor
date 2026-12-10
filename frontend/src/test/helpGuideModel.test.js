import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import {
  GUIDE_AUDIENCES, MAX_QUERY_CHARS, MAX_RESULTS, MAX_TOKENS, OPS_SECTIONS, USER_SECTIONS, buildGuideIndex,
  filterGuideByAudience, guideSectionNumbers, normalizeAudience, queryTokens, searchGuide, snippetParts,
} from '../components/help/helpGuideModel.js'
import { FAQ_COUNTS, FAQ_MAX, FAQ_MIN, faqKeys, faqPrefix } from '../components/help/helpFaq.js'
import { TAB_HELP_SECTION, extractSection } from '../components/HelpDrawer.jsx'
import { VALID_TABS } from '../utils/appRoutes.js'
import { foldSearchText } from '../utils/monitorFilters.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Yardım sayfası (D3 paketi, 2026-12-03, öneri 15): okur görünümü + kılavuz araması (saf kurallar) ve çekmece SSS kapısı.
 * Kapılar GERÇEK kılavuzları okur: her numaralı üst bölüm tam bir okur kümesinde; her sekmenin yardım bölümü iki dilde
 * var ve 3–5 sorusu iki dilde dolu.
 */
const ASSETS = path.resolve(__dirname, '..', 'assets')
const GUIDE_TR = fs.readFileSync(path.join(ASSETS, 'whitepaper.md'), 'utf8')
const GUIDE_EN = fs.readFileSync(path.join(ASSETS, 'whitepaper.en.md'), 'utf8')

const SAMPLE = [
  '# Kılavuz',
  'önsöz metni',
  '## İçindekiler',
  '- [1. Ürün](#1-urun)',
  '## 1. Ürün',
  'Ürün anlatımı İzleme ve **sertifika**.',
  '### 1.1 Alt bölüm',
  'İstanbul saatine göre çalışır.',
  '```',
  '## 4. Kod içinde başlık değil',
  '```',
  '## 4. Mimari',
  'Spring Boot ve PostgreSQL.',
  '## 14. Ekranlar',
  'ekran metni şifre ışık',
].join('\n')

describe('okur görünümü', () => {
  it('her numaralı üst bölüm (TR ve EN) TAM bir kümede; numaralar iki dilde aynı', () => {
    const tr = guideSectionNumbers(GUIDE_TR)
    const en = guideSectionNumbers(GUIDE_EN)
    expect(tr.length).toBeGreaterThan(10)
    expect(en).toEqual(tr)
    const user = new Set(USER_SECTIONS)
    const ops = new Set(OPS_SECTIONS)
    for (const n of tr) expect(Number(user.has(n)) + Number(ops.has(n)), `bölüm ${n}`).toBe(1)
    for (const n of [...user, ...ops]) expect(tr, `küme ${n} kılavuzda yok`).toContain(n)
  })

  it('bilinmeyen görünüm "Tümü"dür; Tümü kılavuzu AYNEN verir', () => {
    expect(GUIDE_AUDIENCES).toEqual(['all', 'user', 'ops'])
    expect(normalizeAudience('xyz')).toBe('all')
    expect(normalizeAudience(undefined)).toBe('all')
    expect(filterGuideByAudience(SAMPLE, 'all')).toBe(SAMPLE)
    expect(filterGuideByAudience(SAMPLE, 'bozuk')).toBe(SAMPLE)
  })

  it('kullanıcı görünümü: önsöz kalır, numarasız İçindekiler ve ops bölümü düşer; kod çitindeki ## bölüm sınırı değildir', () => {
    const u = filterGuideByAudience(SAMPLE, 'user')
    expect(u).toContain('önsöz metni')
    expect(u).not.toContain('## İçindekiler')
    expect(u).toContain('## 1. Ürün')
    expect(u).toContain('### 1.1 Alt bölüm')
    expect(u).toContain('## 4. Kod içinde başlık değil')   // çit içi — 1. bölümün parçası
    expect(u).not.toContain('Spring Boot')
    expect(u).toContain('## 14. Ekranlar')
    const o = filterGuideByAudience(SAMPLE, 'ops')
    expect(o).toContain('Spring Boot')
    expect(o).not.toContain('Ürün anlatımı')
    expect(o).not.toContain('ekran metni')
  })

  it('gerçek kılavuz: kullanıcı görünümünde §14 ekranları var, §15 prosedürler yok; ops tersi', () => {
    const u = filterGuideByAudience(GUIDE_TR, 'user')
    expect(u).toMatch(/^## 14\. /m)
    expect(u).not.toMatch(/^## 15\. /m)
    const o = filterGuideByAudience(GUIDE_EN, 'ops')
    expect(o).toMatch(/^## 15\. /m)
    expect(o).not.toMatch(/^## 14\. /m)
  })
})

describe('kılavuz araması', () => {
  const index = buildGuideIndex(SAMPLE)

  it('dizin ## ve ### başlıklarından; çit içindeki satır başlık sayılmaz; kimlik slug', () => {
    expect(index.map((s) => s.title)).toEqual(['İçindekiler', '1. Ürün', '1.1 Alt bölüm', '4. Mimari', '14. Ekranlar'])
    expect(index[1].level).toBe(2)
    expect(index[2].level).toBe(3)
    expect(index[2].plain).toContain('Kod içinde başlık değil')
  })

  it('Türkçe katlama: "istanbul", "ISTANBUL", "İstanbul" aynı; "sifre" şifreyi, "isik" ışığı bulur', () => {
    for (const q of ['istanbul', 'ISTANBUL', 'İstanbul', 'istanbul saati']) {
      expect(searchGuide(index, q).results.map((r) => r.title), q).toEqual(['1.1 Alt bölüm'])
    }
    expect(searchGuide(index, 'sifre isik').results.map((r) => r.title)).toEqual(['14. Ekranlar'])
  })

  it('her sözcük geçmeli (VE); başlıktaki eşleşme önce gelir', () => {
    expect(searchGuide(index, 'spring yok-boyle-bir-sey').total).toBe(0)
    const r = searchGuide(index, 'ürün')
    expect(r.results[0].title).toBe('1. Ürün')
    expect(r.results[0].inTitle).toBe(true)
  })

  it('kısa / boş sorgu sonuç vermez; sözcük ve uzunluk sınırları', () => {
    expect(searchGuide(index, '').tokens).toEqual([])
    expect(searchGuide(index, 'a').tokens).toEqual([])
    expect(queryTokens('a b c d e f g h').length).toBeLessThanOrEqual(MAX_TOKENS)
    expect(queryTokens('x'.repeat(MAX_QUERY_CHARS * 3))[0].length).toBe(MAX_QUERY_CHARS)
    expect(queryTokens('aa aa aa')).toEqual(['aa'])
  })

  it('sonuç en çok MAX_RESULTS; toplam ve kesilme bildirilir', () => {
    const big = Array.from({ length: 40 }, (_, i) => `## Bölüm ${i}\nortak kelime`).join('\n')
    const r = searchGuide(buildGuideIndex(big), 'ortak')
    expect(r.total).toBe(40)
    expect(r.results.length).toBe(MAX_RESULTS)
    expect(r.truncated).toBe(true)
  })

  it('parçacık eşleşmeyi vurgular, metni değiştirmez; uzun metinde … ile kesilir', () => {
    const plain = 'Uzun bir giriş '.repeat(20) + 'İstanbul saati burada ' + 'son metin '.repeat(30)
    const parts = snippetParts(plain, foldSearchText(plain), ['istanbul'])
    expect(parts.find((p) => p.hit).text).toBe('İstanbul')
    expect(parts[0].text).toBe('…')
    expect(parts[parts.length - 1].text).toBe('…')
    expect(snippetParts('', '', ['x'])).toEqual([])
  })

  it('gerçek kılavuz: Türkçe sorgu doğru bölümü bulur ve kısa sürede biter (doğrusal)', () => {
    const idx = buildGuideIndex(GUIDE_TR)
    const t0 = performance.now()
    const r = searchGuide(idx, 'kesinti takvimi')
    const ms = performance.now() - t0
    expect(r.total).toBeGreaterThan(0)
    expect(ms).toBeLessThan(500)
    const en = searchGuide(buildGuideIndex(GUIDE_EN), 'skip to content')
    expect(en.total).toBeGreaterThan(0)
  })
})

describe('yardım çekmecesi SSS kapısı', () => {
  const tabs = [...VALID_TABS].filter((t) => t !== 'help')

  it('her sekmenin bir kılavuz bölümü var ve bölüm iki dilde de bulunur', () => {
    for (const tab of tabs) {
      const n = TAB_HELP_SECTION[tab]
      expect(n, `sekme ${tab} bölüm eşlemesi yok`).toBeTruthy()
      expect(extractSection(GUIDE_TR, n), `TR ${n}`).not.toBeNull()
      expect(extractSection(GUIDE_EN, n), `EN ${n}`).not.toBeNull()
    }
  })

  it('eşlenen her bölümün 3–5 sorusu var; her anahtar iki dilde dolu; fazla anahtar yok', () => {
    const sections = new Set(Object.values(TAB_HELP_SECTION))
    for (const n of sections) {
      const c = FAQ_COUNTS[n]
      expect(c, `bölüm ${n} soruları yok`).toBeGreaterThanOrEqual(FAQ_MIN)
      expect(c).toBeLessThanOrEqual(FAQ_MAX)
      for (const k of faqKeys(n)) {
        for (const key of [k.q, k.a]) {
          expect(typeof TR[key] === 'string' && TR[key].trim().length > 5, `TR ${key}`).toBe(true)
          expect(typeof EN[key] === 'string' && EN[key].trim().length > 5, `EN ${key}`).toBe(true)
        }
      }
    }
    for (const dict of [TR, EN]) {
      for (const key of Object.keys(dict).filter((k) => k.startsWith('helpfaq.'))) {
        const m = /^helpfaq\.s(\d+)_(\d+)\.(\d+)\.(q|a)$/.exec(key)
        expect(m, `bozuk anahtar ${key}`).not.toBeNull()
        const sec = `${m[1]}.${m[2]}`
        expect(Number(m[3]), `fazla anahtar ${key}`).toBeLessThanOrEqual(FAQ_COUNTS[sec] || 0)
      }
    }
  })

  it('faqKeys / faqPrefix biçimi; bilinmeyen bölüm → boş', () => {
    expect(faqPrefix('14.4')).toBe('helpfaq.s14_4')
    expect(faqKeys('14.4')[0]).toEqual({ id: 'helpfaq.s14_4.1', q: 'helpfaq.s14_4.1.q', a: 'helpfaq.s14_4.1.a' })
    expect(faqKeys('99.9')).toEqual([])
  })

  it('kılavuzda "SiteMonitor" bitişik yazılmaz (D3 bölümleri)', () => {
    for (const n of ['14.34', '14.35', '14.36', '14.37', '14.38', '14.39', '14.40']) {
      expect(extractSection(GUIDE_TR, n)).not.toMatch(/SiteMonitor/)
      expect(extractSection(GUIDE_EN, n)).not.toMatch(/SiteMonitor/)
    }
  })
})
