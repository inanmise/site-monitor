import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * KAPI (2026-10-10, kullanıcı bildirimi: "takımı yöneten müdürler kısmındaki kayma" — "bu sorunları bir daha yapmayalım"):
 * shadcn `Badge` içeriği ORTALAR ve taşanı gizler (`overflow-hidden`). Uzun bir kişi / takım adı sığmayınca İKİ yandan
 * taşıyor, adın BAŞI ve sonu kırpılıyordu ("…enk Çil (Teknoloji Servis Yönetimi Bölüm"); `truncate`'in üç noktası da
 * inline-flex'te çıkmaz. Kurallar:
 *  1. Rozet tabanı `justify-center-safe` (CSS `safe center`) — taşma yalnız sonda, adın başı daima görünür.
 *  2. Hiçbir `<Badge>` `truncate` taşımaz — ad / uzun metin rozette KESİLMEZ; ya düz metin (sarar) ya da rozet
 *     `whitespace-normal [overflow-wrap:anywhere]` ile sarar.
 *  3. (2026-12-24, inceleme: ~25 yerde kırpma rozetin İÇİNDEKİ bir öğedeydi — açılış etiketi temizdi, kapı görmüyordu.)
 *     `<Badge>` ve `<…Badge>` sarmalayıcılarının (ToneBadge, StatusBadge …) GÖVDESİNDEKİ hiçbir öğe metni kırpmaz:
 *     `truncate`, `line-clamp-*`, `text-ellipsis` yok. Sarmak için `components/ui/badgeWrap.js` (`BADGE_WRAP` rozete,
 *     `BADGE_TEXT` metin öğesine). Sınıfı bir değişkenden gelen kırpma (ör. TeamBadge'in iç `body`'si) bu taramaya
 *     görünmez — TeamBadge'de adın tamamı için `wrap` verilir.
 */
const SRC = path.resolve(__dirname, '..')

function walk(dir, acc = []) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    if (e.isDirectory()) {
      if (e.name === 'test' || e.name === 'assets' || e.name === 'shadcn') continue
      walk(path.join(dir, e.name), acc)
    } else if (/\.jsx?$/.test(e.name)) acc.push(path.join(dir, e.name))
  }
  return acc
}

/** Açılış etiketinin sonundaki `>` konumu — tırnak ve `{…}` içindeki `>` sayılmaz (`title={a > b}`). */
function tagEnd(src, from) {
  let depth = 0
  let quote = null
  let i = from
  for (; i < src.length; i++) {
    const c = src[i]
    if (quote) { if (c === quote && src[i - 1] !== '\\') quote = null; continue }
    if (c === '"' || c === "'" || c === '`') { quote = c; continue }
    if (c === '{') depth++
    else if (c === '}') depth--
    else if (c === '>' && depth === 0) break
  }
  return i
}

/** `<Badge …>` açılış etiketlerinin tam metni — çok satırlı ve `{…}` içeren öznitelikler dahil. */
export function badgeTags(src) {
  const out = []
  const re = /<Badge(?=[\s>/])/g
  let m
  while ((m = re.exec(src))) {
    const i = tagEnd(src, m.index + 6)
    out.push({ index: m.index, text: src.slice(m.index, i + 1) })
  }
  return out
}

/** Satırın yorum satırı olup olmadığı (`*` / `//` / `/*` ile başlar) — belge yorumundaki `<Badge>` öğe sayılmaz. */
function inCommentLine(src, index) {
  const lineStart = src.lastIndexOf('\n', index - 1) + 1
  return /^\s*(\*|\/\/|\/\*)/.test(src.slice(lineStart, index))
}

/**
 * `<Badge>` ve `<…Badge>` öğelerinin gövdeleri: açılış etiketinden EŞLEŞEN kapanışa kadar (aynı adlı iç içe öğe
 * derinlikle sayılır). Kendiliğinden kapanan öğenin (`<TeamBadge … />`) gövdesi yoktur, listeye girmez.
 */
export function badgeElements(src) {
  const out = []
  const re = /<((?:[A-Z][A-Za-z]*)?Badge)(?=[\s>/])/g
  let m
  while ((m = re.exec(src))) {
    const name = m[1]
    if (inCommentLine(src, m.index)) continue
    const end = tagEnd(src, m.index + 1 + name.length)
    if (src.slice(m.index, end + 1).endsWith('/>')) continue
    const inner = new RegExp(`<${name}(?=[\\s>/])|</${name}>`, 'g')
    inner.lastIndex = end + 1
    let depth = 1
    let close = -1
    let mm
    while ((mm = inner.exec(src))) {
      if (mm[0].startsWith('</')) {
        if (--depth === 0) { close = mm.index; break }
      } else {
        const e2 = tagEnd(src, mm.index + 1 + name.length)
        if (!src.slice(mm.index, e2 + 1).endsWith('/>')) depth++
        inner.lastIndex = e2 + 1
      }
    }
    if (close < 0) continue
    out.push({ index: m.index, name, body: src.slice(end + 1, close) })
  }
  return out
}

/** Metni kırpan sınıf: `truncate`, `line-clamp-N` (`line-clamp-none` kırpmaz), `text-ellipsis` — `sm:` gibi önekler dahil. */
const CLIP = /\btruncate\b|line-clamp-(?!none)|\btext-ellipsis\b/

/** Gövdesinde kırpma olan rozet öğeleri (JSX yorumları `{/* … *\/}` sayılmaz). */
export function badgeClipHits(src) {
  return badgeElements(src).filter((el) => CLIP.test(el.body.replace(/\{\/\*[\s\S]*?\*\/\}/g, '')))
}

/**
 * İzin listesi — yalnız gerçekten gerekirse, dosya yolu → tek satırlık gerekçe. BOŞ kalması hedeflenir; kullanılmayan
 * (artık kırpma içermeyen) kayıt testi düşürür.
 */
const CONTENT_ALLOW = {}

describe('rozette ad kesilmez (Badge kapısı)', () => {
  it('Badge tabanı safe center — taşan içeriğin başı kırpılmaz', () => {
    // Yorum satırları sayılmaz (sapmanın gerekçesi `justify-center` adını anar)
    const code = fs.readFileSync(path.join(SRC, 'components/shadcn/badge.jsx'), 'utf8')
      .split('\n').filter((l) => !l.trim().startsWith('//')).join('\n')
    expect(code).toMatch(/justify-center-safe/)
    expect(code).not.toMatch(/\bjustify-center(?!-safe)\b/)
  })

  it('hiçbir <Badge> truncate taşımaz', () => {
    const hits = []
    for (const f of walk(SRC)) {
      const src = fs.readFileSync(f, 'utf8')
      for (const tag of badgeTags(src)) {
        if (/\btruncate\b/.test(tag.text)) {
          const line = src.slice(0, tag.index).split('\n').length
          hits.push(`${path.relative(SRC, f)}:${line}`)
        }
      }
    }
    expect(hits, 'Badge içinde truncate — adı kesmek yerine sarın (whitespace-normal [overflow-wrap:anywhere]) ya da düz metin kullanın').toEqual([])
  })

  it('rozetin İÇİNDEKİ hiçbir öğe metni kırpmaz (truncate / line-clamp- / text-ellipsis)', () => {
    const hits = []
    const used = new Set()
    for (const f of walk(SRC)) {
      const rel = path.relative(SRC, f).split(path.sep).join('/')
      const src = fs.readFileSync(f, 'utf8')
      for (const el of badgeClipHits(src)) {
        if (CONTENT_ALLOW[rel]) { used.add(rel); continue }
        const line = src.slice(0, el.index).split('\n').length
        hits.push(`${rel}:${line} <${el.name}>`)
      }
    }
    expect(hits, 'Rozet içinde kırpılan metin — çocuk öğeden kırpmayı kaldırın, BADGE_TEXT ile sarın, rozete BADGE_WRAP verin (components/ui/badgeWrap.js)').toEqual([])
    expect(Object.keys(CONTENT_ALLOW).filter((k) => !used.has(k)), 'izin listesinde artık kırpma içermeyen kayıt — silin').toEqual([])
  })

  it('etiket tarayıcı çok satırlı ve süslü parantezli etiketi bütün okur (kapının kendisi)', () => {
    const src = `<Badge variant="x"\n  className={cn('a', on && 'truncate')}\n  title={\`\${a > b}\`}>ad</Badge> <Badge>b</Badge>`
    const tags = badgeTags(src)
    expect(tags).toHaveLength(2)
    expect(tags[0].text).toContain("'truncate'")
    expect(tags[0].text.endsWith('>')).toBe(true)
    expect(tags[1].text).toBe('<Badge>')
  })

  it('gövde tarayıcı iç içe, sarmalayıcı ve kendiliğinden kapanan rozeti doğru ayırır (kapının kendisi)', () => {
    const src = [
      '<Badge className="x" title={a > b}><span className="truncate">ad</span></Badge>',
      '<Badge><Badge>iç</Badge><span className="line-clamp-2">uzun</span></Badge>',
      '<TeamBadge teamId={1} />',
      '<ToneBadge tone="warn">',
      "  <span className={cn('min-w-0', 'text-ellipsis')}>c</span>",
      '</ToneBadge>',
      '<Badge className="whitespace-normal"><span className="min-w-0 [overflow-wrap:anywhere]">d</span>{/* truncate yok */}</Badge>',
      '<Badge><span className="sm:line-clamp-none">e</span></Badge>',
      ' * Belge yorumu: <Badge><span className="truncate">örnek</span></Badge>',
      '<StatusBadge><span className="md:truncate">f</span></StatusBadge>',
    ].join('\n')
    const els = badgeElements(src)
    // Kendiliğinden kapanan TeamBadge ve yorum satırındaki örnek öğe değil; dış + iç Badge ayrı öğeler.
    expect(els.map((e) => e.name)).toEqual(['Badge', 'Badge', 'Badge', 'ToneBadge', 'Badge', 'Badge', 'StatusBadge'])
    expect(els[1].body).toContain('<Badge>iç</Badge>')
    expect(els[2].body).toBe('iç')
    const hits = badgeClipHits(src)
    const lineOf = (el) => src.slice(0, el.index).split('\n').length
    // 1: çocukta truncate · 2: dış rozetin gövdesinde line-clamp-2 · 4: sarmalayıcıda text-ellipsis · 10: önekli truncate
    expect(hits.map(lineOf)).toEqual([1, 2, 4, 10])
  })
})
