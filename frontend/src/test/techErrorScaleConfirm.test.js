import { describe, expect, it } from 'vitest'
import {
  SCALE_OK_MAX_CHARS, canonicalValues, normalizeValues, scaleOkValue, scaleOkWellFormed, scaleText,
} from '../components/techerror/techErrorModel.js'
import {
  readinessCounts, readinessKey, reportReadiness, scaleConfirmed, scaleWarning,
} from '../components/techerror/readinessModel.js'
import { sectionReadyText } from '../components/techerror/SectionCollapse.jsx'
import { readinessConfirmText, readinessConfirmTitle } from '../components/techerror/ReadinessParts.jsx'
import { javaStringTable, readJavaMain, readJavaTest } from './helpers/javaTable.js'

// B2 birim sorusunun onayı (2026-12-25, kullanıcı isteği: "onaylanacak bir yer yok, eksik yer var gibi gösteriyor"):
// kanonik sayı metni sunucudaki TechErrorScaleCheck.text ile TEK doğruluk tablosunu paylaşır; onay yalnız şu anki iki değer
// tam saklanan metni verirken geçerlidir ve hazırlık özetlerinde sayılmaz.

const JAVA = readJavaTest('service/techerror/TechErrorScaleCheckTest.java')
const TEXT_TABLE = javaStringTable(JAVA, 'TEXT_TABLE')

// Basit çevirmen: anahtar + argümanlar (metin seçimi denetlenir, dil sözlüğü değil)
const t = (k, ...a) => (a.length ? `${k}(${a.join(',')})` : k)

describe('kanonik sayı metni (Java ikizi)', () => {
  it('doğruluk tablosu Java kaynağından okunur ve birebir tutar', () => {
    expect(TEXT_TABLE.length).toBeGreaterThanOrEqual(15)
    for (const [input, want] of TEXT_TABLE) expect(scaleText(Number(input)), input).toBe(want)
  })

  it('sayı olmayan girdi metin vermez; en uzun metin sunucudaki sınırla aynı', () => {
    expect(scaleText(null)).toBeNull()
    expect(scaleText('12')).toBeNull()
    expect(scaleText(Number.NaN)).toBeNull()
    expect(scaleText(Infinity)).toBeNull()
    const main = readJavaMain('service/techerror/TechErrorScaleCheck.java')
    expect(main).toMatch(new RegExp(`MAX_CHARS\\s*=\\s*${SCALE_OK_MAX_CHARS}\\b`))
  })

  it('onay değeri "bu ay|geçen ay"; biçim denetimi', () => {
    expect(scaleOkValue(1000, 1000000)).toBe('1000|1000000')
    expect(scaleOkValue(0.30000000000000004, 12.5)).toBe('0.3|12.5')
    expect(scaleOkValue(null, 5)).toBeNull()
    expect(scaleOkValue(5, undefined)).toBeNull()
    expect(scaleOkWellFormed('1000|1000000')).toBe(true)
    expect(scaleOkWellFormed('-0.5|2')).toBe(true)
    expect(scaleOkWellFormed('1e3|5')).toBe(false)
    expect(scaleOkWellFormed('1000')).toBe(false)
    expect(scaleOkWellFormed('1.000|5')).toBe(true)
    expect(scaleOkWellFormed(`${'1'.repeat(60)}|${'2'.repeat(60)}`)).toBe(false)
    expect(scaleOkWellFormed(12)).toBe(false)
  })
})

const TEMPLATE = {
  lang: 'tr',
  sections: [
    { id: 'summary', kind: 'metrics', title: 'Veriler', fields: [
      { id: 'total', label: 'Toplam', type: 'number' },
      { id: 'rate', label: 'Oran', type: 'percent' },
      { id: 'note', label: 'Not', type: 'text' },
      { id: 'q', label: 'Kesinti?', type: 'yesno' },
      { id: 'hidden', label: 'Gizli', type: 'number', skip_if_no: 'q' },
    ] },
  ],
}

describe('istemci süzgeci (canonicalValues = sunucu kuralının aynası)', () => {
  it('yalnız sayı / yüzde alanında, değeri tutan, iyi biçimli onay kalır; boş yazılmaz', () => {
    const draft = normalizeValues({
      fields: { total: 1000, rate: 0.5, note: 'x', q: false, hidden: 9 },
      scale_ok: {
        total: '1000|1000000', // tutar
        rate: '0.7|9', // bu ay tutmuyor
        note: '1|2', // metin alanı
        hidden: '9|900', // muaf
        ghost: '1|2', // şablonda yok
      },
    })
    expect(canonicalValues(draft, TEMPLATE).scale_ok).toEqual({ total: '1000|1000000' })
    // Evet/hayır alanı onay taşımaz
    const yn = normalizeValues({ fields: { total: 1000, q: true }, scale_ok: { total: '1000|1000000', q: '1|2' } })
    expect(canonicalValues(yn, TEMPLATE).scale_ok).toEqual({ total: '1000|1000000' })
    // Girdi sayısı şablondaki alan sayısını aşarsa hepsi düşer (sunucudaki süzgeçle aynı sınır)
    const flood = normalizeValues({ fields: { total: 1000 },
      scale_ok: { total: '1000|1000000', a: '1|2', b: '1|2', c: '1|2', d: '1|2', e: '1|2' } })
    expect('scale_ok' in canonicalValues(flood, TEMPLATE)).toBe(false)
    expect('scale_ok' in canonicalValues(normalizeValues({ fields: { total: 5 } }), TEMPLATE)).toBe(false)
    expect('scale_ok' in canonicalValues(normalizeValues({ fields: { total: 5 }, scale_ok: { total: '6|1' } }), TEMPLATE)).toBe(false)
  })

  it('normalizeValues yüklenen onayı taslağa taşır (kopya — kaynak değişmez)', () => {
    const src = { fields: { total: 1000 }, scale_ok: { total: '1000|1000000' } }
    const n = normalizeValues(src)
    expect(n.scale_ok).toEqual({ total: '1000|1000000' })
    n.scale_ok.total = 'x'
    expect(src.scale_ok.total).toBe('1000|1000000')
    expect(normalizeValues({}).scale_ok).toEqual({})
  })
})

describe('scaleConfirmed', () => {
  it('şu anki iki değer saklanan metni verirken geçerli; biri değişince soru geri gelir', () => {
    const ok = { total: '1000|1000000' }
    expect(scaleConfirmed('total', 1000, 1000000, ok)).toBe(true)
    expect(scaleConfirmed('total', 1001, 1000000, ok)).toBe(false)
    expect(scaleConfirmed('total', 1000, 999999, ok)).toBe(false)
    expect(scaleConfirmed('total', 1000, null, ok)).toBe(false)
    expect(scaleConfirmed('total', 1000, 1000000, null)).toBe(false)
    expect(scaleConfirmed('other', 1000, 1000000, ok)).toBe(false)
    // scaleWarning saf kalır — onaydan habersiz
    expect(scaleWarning({ type: 'number' }, 1000, 1000000)).toEqual({ dir: 'down', ratio: 0.001 })
  })
})

describe('hazırlık: onaylanan soru sayılmaz', () => {
  const full = { total: 1000, rate: 0.5, note: 'x', q: true, hidden: 3 }
  const prev = { total: 1000000, rate: 0.5, hidden: 3 }

  it('onaysız: çip uyarısı + bölüm uyarı sayısı; onaylı: kalem yok, rapor hazır', () => {
    const before = reportReadiness({ template: TEMPLATE, values: { fields: full }, previousFields: prev, images: [] })
    expect(before.warnings).toBe(1)
    expect(before.empty).toBe(0)
    expect(before.items[0]).toMatchObject({ kind: 'scale', severity: 'warning', fieldId: 'total' })
    expect(before.bySection).toEqual({ summary: 1 })
    expect(before.checkBySection).toEqual({ summary: 1 })
    expect(before.ready).toBe(false)

    const after = reportReadiness({ template: TEMPLATE, values: { fields: full, scale_ok: { total: '1000|1000000' } },
      previousFields: prev, images: [] })
    expect(after.items).toEqual([])
    expect(after.warnings).toBe(0)
    expect(after.checkBySection).toEqual({})
    expect(after.ready).toBe(true)

    // Değer değişti: eski onay tutmaz, soru geri gelir
    const changed = reportReadiness({ template: TEMPLATE, values: { fields: { ...full, total: 2000 }, scale_ok: { total: '1000|1000000' } },
      previousFields: prev, images: [] })
    expect(changed.warnings).toBe(1)
  })

  it('readinessKey / readinessCounts: uyarı sayısı ayrı taşınır; eski anahtar biçimi aynı', () => {
    expect(readinessKey({ b: 2, a: 1 })).toBe('a:1|b:2')
    expect(readinessKey({ b: 2, a: 1 }, { b: 2 })).toBe('a:1|b:2/2')
    const m = readinessCounts('a:1|b:3/2')
    expect(m.get('a')).toEqual({ n: 1, check: 0 })
    expect(m.get('b')).toEqual({ n: 3, check: 2 })
    expect(readinessCounts('').size).toBe(0)
  })

  it('bölüm rozeti: yalnız uyarı kalmışsa "eksik" demez', () => {
    expect(sectionReadyText(t, 2, 0)).toBe('te.ready.sectionBadge(2)')
    expect(sectionReadyText(t, 1, 0)).toBe('te.ready.sectionBadge.one(1)')
    expect(sectionReadyText(t, 0, 1)).toBe('te.ready.sectionBadgeCheck.one(1)')
    expect(sectionReadyText(t, 0, 3)).toBe('te.ready.sectionBadgeCheck(3)')
    expect(sectionReadyText(t, 2, 1)).toBe('te.ready.sectionBadgeBoth(2,1)')
  })

  it('gönderim / onay özeti: yalnız uyarı kalmışsa "uyarı" der, boş alan sayısı yoksa "eksik" demez', () => {
    const onlyWarn = { items: [{ severity: 'warning' }], empty: 0, emptySlots: 0, warnings: 1 }
    expect(readinessConfirmText(onlyWarn, t, 'send')).toBe('te.ready.confirmSendCheck.one')
    expect(readinessConfirmText(onlyWarn, t, 'approval')).toBe('te.ready.confirmApprovalCheck.one')
    expect(readinessConfirmTitle(onlyWarn, t)).toBe('te.ready.confirmTitleCheck')
    const twoWarn = { items: [{ severity: 'warning' }, { severity: 'warning' }], empty: 0, emptySlots: 0, warnings: 2 }
    expect(readinessConfirmText(twoWarn, t, 'send')).toBe('te.ready.confirmSendCheck(2)')
    const mixed = { items: [{ severity: 'empty' }, { severity: 'warning' }], empty: 1, emptySlots: 0, warnings: 1 }
    expect(readinessConfirmText(mixed, t, 'send')).toMatch(/^te\.ready\.confirmSend\(2,/)
    expect(readinessConfirmTitle(mixed, t)).toBe('te.ready.confirmTitle')
    expect(readinessConfirmText({ items: [], empty: 0, warnings: 0 }, t, 'send')).toBeNull()
  })
})
