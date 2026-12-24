import { describe, it, expect } from 'vitest'
import { readJavaMain, readJavaTest, unescapeJava } from './helpers/javaTable.js'
import {
  LINKS_MAX, LINK_LABEL_MAX, LINK_PARAMS_MAX, LINK_PARAM_VALUE_MAX, LINK_URL_MAX, NOTE_MAX,
  appLinkFromUrl, draftToLink, isLinkableTab, labelProblem, linkHost, linkTarget, linkToDraft, linkableTabs,
  normalizeLink, normalizeLinks, normalizeNote, noteLength, noteProblem, sameLinks, toLinkUrl, validLinkUrl,
} from '../components/mydash/personalModel.js'

/**
 * Kişisel Panom "Not" ve "Hızlı bağlantılar" kutularının saf kuralları (P-B, 2026-12-24). Sunucu
 * (UserPreferencesService) aynı kuralları uygular; sınırlar ve dış adres doğruluk tablosu Java kaynağından okunur.
 */
const JAVA = readJavaMain('service/UserPreferencesService.java')
const javaInt = (name) => Number(JAVA.match(new RegExp(`static final int ${name} = (\\d+);`))?.[1])

/** Java testindeki `quickLinkUrlRule` geçerli / geçersiz listeleri (iki taraf aynı tabloyu paylaşır). */
function javaUrlTable() {
  const src = readJavaTest('service/UserPreferencesServiceTest.java')
  const start = src.indexOf('void quickLinkUrlRule()')
  const body = src.slice(start, src.indexOf('@Test', start))
  const lists = body.split('for (String ').slice(1).map((chunk) => {
    const inner = chunk.slice(chunk.indexOf('List.of('), chunk.indexOf(')) {'))
    return [...inner.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((m) => unescapeJava(m[1]))
  })
  return { ok: lists[0], bad: lists[1] }
}

describe('sınırlar sunucuyla aynı', () => {
  it('not, bağlantı sayısı, ad, adres, parametre sınırları Java sabitleri', () => {
    expect(NOTE_MAX).toBe(javaInt('MAX_NOTE_CHARS'))
    expect(LINKS_MAX).toBe(javaInt('MAX_QUICK_LINKS'))
    expect(LINK_LABEL_MAX).toBe(javaInt('MAX_LINK_LABEL'))
    expect(LINK_URL_MAX).toBe(javaInt('MAX_LINK_URL'))
    expect(LINK_PARAMS_MAX).toBe(javaInt('MAX_LINK_PARAMS'))
    expect(LINK_PARAM_VALUE_MAX).toBe(javaInt('MAX_LINK_PARAM_VALUE'))
  })

  it('dış adres kuralı Java doğruluk tablosuyla aynı (validLinkUrl)', () => {
    const { ok, bad } = javaUrlTable()
    expect(ok.length).toBeGreaterThan(4)
    expect(bad.length).toBeGreaterThan(10)
    for (const u of ok) expect(validLinkUrl(u), u).toBe(true)
    for (const u of bad) expect(validLinkUrl(u), u).toBe(false)
    expect(validLinkUrl('https://' + 'a'.repeat(495))).toBe(false)
    expect(validLinkUrl('https://' + 'a'.repeat(492))).toBe(true)
  })
})

describe('not', () => {
  it('satır sonu korunur, CRLF → LF, baş / son boşluk kırpılır; boş not null', () => {
    expect(normalizeNote('  Vardiya:\r\n- yedek al\r\n\tsonra kontrol et  ')).toBe('Vardiya:\n- yedek al\n\tsonra kontrol et')
    expect(normalizeNote(' \n\t ')).toBeNull()
    expect(normalizeNote(42)).toBeNull()
    expect(noteProblem('')).toBeNull()
    expect(noteProblem(null)).toBeNull()
  })

  it('en çok 1000 kod noktası (emoji tek sayılır); kontrol / yön / satır ayırıcı karakter geçersiz', () => {
    expect(normalizeNote('ç'.repeat(1000))).toBe('ç'.repeat(1000))
    expect(noteProblem('ç'.repeat(1001))).toBe('tooLong')
    expect(normalizeNote('😀'.repeat(1000))).toHaveLength(2000)
    expect(noteProblem('a\u0007b')).toBe('invalid')
    expect(noteProblem('a‮b')).toBe('invalid')
    expect(noteProblem('a b')).toBe('invalid')
    expect(noteProblem('x'.repeat(5000))).toBe('tooLong')
    expect(noteLength('  ab😀 \n')).toBe(3)
    expect(noteLength(null)).toBe(0)
  })
})

describe('bağlantı adı', () => {
  it('boş / uzun / geçersiz karakter', () => {
    expect(labelProblem('  ')).toBe('empty')
    expect(labelProblem('a'.repeat(60))).toBeNull()
    expect(labelProblem('a'.repeat(61))).toBe('tooLong')
    expect(labelProblem('a\u0000b')).toBe('invalid')
    expect(labelProblem('Ödeme Kanalı — İnternet Şubesi')).toBeNull()
  })
})

describe('bağlantı normalleştirme (sunucu ile aynı)', () => {
  it('Java testindeki karışık listeden aynı üç bağlantı kalır', () => {
    const out = normalizeLinks([
      { label: ' Alarmlar ', tab: 'alerthistory', params: { view: 'open', level: 'CRITICAL' } },
      { label: 'Wiki', url: ' https://wiki.example.com/nobet?x=1#a ' },
      { label: 'Kötü şema', url: 'javascript:alert(1)' },
      { label: 'Kimlik', url: 'https://user:pass@example.com/' },
      { label: 'İkisi', tab: 'dashboard', url: 'https://example.com/' },
      { label: 'Hiçbiri' },
      { label: '  ', tab: 'dashboard' },
      { label: 'Büyük sekme', tab: 'Dashboard' },
      { label: 'tab param', tab: 'dashboard', params: { tab: 'x' } },
      { label: 'boş param', tab: 'dashboard', params: { q: '' } },
      { label: 'Port', url: 'http://10.0.0.5:8443/a' },
      'metin',
    ])
    expect(out).toEqual([
      { label: 'Alarmlar', tab: 'alerthistory', params: { view: 'open', level: 'CRITICAL' } },
      { label: 'Wiki', url: 'https://wiki.example.com/nobet?x=1#a' },
      { label: 'Port', url: 'http://10.0.0.5:8443/a' },
    ])
  })

  it('en çok 12; liste değil / boş → null; bilinmeyen (geleceğin) sekmesi saklanır', () => {
    const many = Array.from({ length: 20 }, (_, i) => ({ label: 'L' + i, tab: 'dashboard' }))
    expect(normalizeLinks(many)).toHaveLength(12)
    expect(normalizeLinks('x')).toBeNull()
    expect(normalizeLinks([])).toBeNull()
    expect(normalizeLink({ label: 'Yeni', tab: 'future-tab' })).toEqual({ label: 'Yeni', tab: 'future-tab' })
    expect(normalizeLink({ label: 'Sayı', tab: 'dashboard', params: { page: 2, on: true } }))
      .toEqual({ label: 'Sayı', tab: 'dashboard', params: { page: '2', on: 'true' } })
    expect(normalizeLink({ label: 'Çok', tab: 'dashboard', params: Object.fromEntries(Array.from({ length: 11 }, (_, i) => ['k' + i, 'v'])) })).toBeNull()
    expect(sameLinks([{ label: ' A ', tab: 'dashboard' }], [{ label: 'A', tab: 'dashboard' }])).toBe(true)
    expect(sameLinks([], undefined)).toBe(true)
  })
})

describe('bağlantı hedefi', () => {
  it('bilinen sekme → tab, Panom ve bilinmeyen sekme tıklanmaz; geçerli adres → url', () => {
    expect(linkTarget({ label: 'a', tab: 'alerthistory', params: { view: 'open' } }))
      .toEqual({ kind: 'tab', tab: 'alerthistory', params: { view: 'open' } })
    expect(linkTarget({ label: 'a', tab: 'future-tab' })).toEqual({ kind: 'none' })
    expect(linkTarget({ label: 'a', tab: 'mydash' })).toEqual({ kind: 'none' })
    expect(linkTarget({ label: 'a', url: 'https://x.example/a' })).toEqual({ kind: 'url', href: 'https://x.example/a' })
    expect(linkTarget({ label: 'a', url: 'javascript:alert(1)' })).toEqual({ kind: 'none' })
    expect(linkTarget(null)).toEqual({ kind: 'none' })
    expect(isLinkableTab('mydash')).toBe(false)
    expect(linkableTabs()).not.toContain('mydash')
    expect(linkableTabs()).toContain('alerthistory')
    expect(linkHost('https://wiki.example.com:8443/a')).toBe('wiki.example.com:8443')
  })
})

describe('yazılan adres', () => {
  it('sorun kodları: boş, şema, kimlik bilgisi, geçersiz, uzun', () => {
    expect(toLinkUrl('  ')).toEqual({ problem: 'empty' })
    expect(toLinkUrl('ftp://a.example/x')).toEqual({ problem: 'scheme' })
    expect(toLinkUrl('javascript:alert(1)')).toEqual({ problem: 'scheme' })
    expect(toLinkUrl('https://u:p@a.example/')).toEqual({ problem: 'credentials' })
    expect(toLinkUrl('wiki.example.com')).toEqual({ problem: 'invalid' })
    expect(toLinkUrl('https://a b.example')).toEqual({ problem: 'invalid' })
    expect(toLinkUrl('https://a.example/' + 'x'.repeat(600))).toEqual({ problem: 'tooLong' })
  })

  it('Türkçe harf ve punycode tarayıcı biçimine çevrilir', () => {
    expect(toLinkUrl('https://wiki.example.com/çay')).toEqual({ url: 'https://wiki.example.com/%C3%A7ay' })
    expect(toLinkUrl('https://öz.example/').url).toMatch(/^https:\/\/xn--/)
  })

  it('kendi uygulama adresi sekme bağlantısına çevrilir; başka köken / bilinmeyen sekme çevrilmez', () => {
    const origin = 'https://sm.example.com'
    expect(appLinkFromUrl('https://sm.example.com/?tab=alerthistory&view=open', origin))
      .toEqual({ tab: 'alerthistory', params: { view: 'open' } })
    expect(appLinkFromUrl('https://other.example.com/?tab=alerthistory', origin)).toBeNull()
    expect(appLinkFromUrl('https://sm.example.com/?tab=nope', origin)).toBeNull()
    expect(appLinkFromUrl('https://sm.example.com/x?tab=alerthistory', origin)).toBeNull()
  })
})

describe('düzenleme taslağı', () => {
  it('geçerli sekme / adres taslağı bağlantıya; hatalar alan alan', () => {
    expect(draftToLink({ label: ' Alarmlar ', kind: 'tab', tab: 'alerthistory', params: { view: 'open' } }))
      .toEqual({ link: { label: 'Alarmlar', tab: 'alerthistory', params: { view: 'open' } }, errors: null })
    expect(draftToLink({ label: 'Wiki', kind: 'url', url: 'https://wiki.example.com' }))
      .toEqual({ link: { label: 'Wiki', url: 'https://wiki.example.com/' }, errors: null })
    expect(draftToLink({ label: '', kind: 'tab', tab: '' }).errors).toEqual({ label: 'label_empty', target: 'tab_empty' })
    expect(draftToLink({ label: 'x', kind: 'url', url: 'ftp://a' }).errors).toEqual({ target: 'url_scheme' })
    expect(draftToLink({ label: 'Panom', kind: 'url', url: 'https://sm.example.com/?tab=alerthistory&q=a' }, 'https://sm.example.com').link)
      .toEqual({ label: 'Panom', tab: 'alerthistory', params: { q: 'a' } })
  })

  it('saklanan bağlantı taslağa ve geri', () => {
    const l = { label: 'Alarmlar', tab: 'alerthistory', params: { view: 'open' } }
    expect(draftToLink(linkToDraft(l)).link).toEqual(l)
    const u = { label: 'Wiki', url: 'https://wiki.example.com/' }
    expect(draftToLink(linkToDraft(u)).link).toEqual(u)
  })

  it('bu sürümün tanımadığı saklı sekme değiştirilmedikçe korunur; başka bilinmeyen sekme seçilemez', () => {
    const future = { label: 'Yeni sayfa', tab: 'gelecek-sekme', params: { x: '1' } }
    const d = linkToDraft(future)
    expect(d.keptTab).toBe('gelecek-sekme')
    expect(draftToLink(d).link).toEqual(future)
    expect(draftToLink({ ...d, tab: 'baska-bilinmeyen' }).errors).toEqual({ target: 'tab_empty' })
    expect(linkToDraft({ label: 'A', tab: 'alerthistory' }).keptTab).toBeUndefined()
  })
})
