import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import {
  CUTOFF_DANGER_DAYS, GUIDANCE_CODES, LIFETIME_BUCKETS, LIFETIME_REGIMES, MANUAL_REASONS, TRAP_STATES,
  cutoffDaysText, cutoffTone, guidanceOf, guidanceText, insightView, lifetimeTone, lifetimeView, parseInsight,
  pinnedView, presentationRenewal, regimeInForce, renewalSheets, renewalsOf, renewalsText, rowBadges, trapView,
} from '../components/pqc/pqcRenewalModel.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Kuantum paket K-C (2026-12-24): saf model. Listeler Java sabitlerinin aynısı (kaynaktan okunur); bilinmeyen asla 0 ya
 * da yeşil; eski sunucu (blok yok) → null.
 */
const JAVA = path.resolve(process.cwd(), '../backend/src/main/java/com/sitemonitor/service/crypto')
const java = (f) => fs.readFileSync(path.join(JAVA, f), 'utf8')
const constOf = (src, name) => {
  const m = src.match(new RegExp(`static final String ${name} = "([^"]+)"`))
  return m ? m[1] : null
}
const tOf = (D) => (k, ...a) => {
  const v = D[k]
  if (typeof v !== 'string') return k
  return v.replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)]))
}
const t = tOf(TR)

describe('Java sabitleriyle aynı listeler', () => {
  it('TRAP_STATES = PqcRenewalTrap.STATES (sıra kalıcı)', () => {
    const src = java('PqcRenewalTrap.java')
    const m = src.match(/STATES = List\.of\(([^)]*)\)/)
    const names = m[1].split(',').map((s) => s.trim())
    expect(names.map((n) => constOf(src, n))).toEqual(TRAP_STATES)
  })
  it('GUIDANCE_CODES = PqcIssuerGuidance.CODES, kesim günü aynı', () => {
    const src = java('PqcIssuerGuidance.java')
    const m = src.match(/CODES = List\.of\(([^)]*)\)/)
    expect(m[1].split(',').map((s) => constOf(src, s.trim()))).toEqual(GUIDANCE_CODES)
    // İlk GÜVENLİ gün (Mozilla bug 2104141: WE1–WE5 en geç 2027-01-11'de duruyor)
    expect(src).toMatch(/GTS_WE_P256_SAFE_FROM = LocalDate\.of\(2027, 1, 12\)/)
    for (const n of ['we1', 'we2', 'we3', 'we4', 'we5']) expect(src).toContain(`"${n}"`)
  })
  it('LIFETIME_REGIMES / BUCKETS / MANUAL_REASONS = PqcLifetime', () => {
    const src = java('PqcLifetime.java')
    const regs = [...src.matchAll(/new Regime\("([a-z0-9]+)", (\d+), LocalDate\.of\((\d+), (\d+), (\d+)\)\)/g)]
      .map((r) => ({ key: r[1], days: Number(r[2]), from: `${r[3]}-${r[4].padStart(2, '0')}-${r[5].padStart(2, '0')}` }))
    expect(regs).toEqual(LIFETIME_REGIMES)
    const b = src.match(/BUCKETS = List\.of\(([^)]*)\)/)[1].split(',').map((s) => s.trim().replace(/"/g, ''))
    expect(b).toEqual(LIFETIME_BUCKETS)
    const mr = src.match(/MANUAL_REASONS = List\.of\(([^)]*)\)/)[1].split(',').map((s) => constOf(src, s.trim()))
    expect(mr).toEqual(MANUAL_REASONS)
  })
})

describe('dinamik anahtarlar iki dilde var', () => {
  it('kova, neden, halka, hüküm, rehber anahtarları', () => {
    const keys = [
      ...LIFETIME_BUCKETS.map((b) => `pqp.kc.bucket.${b}`),
      ...MANUAL_REASONS.map((r) => `pqp.kc.reason.${r}`),
      ...['INTERMEDIATE', 'ROOT', 'BOTH'].map((r) => `pqp.kc.ring.${r}`),
      ...TRAP_STATES.filter((s) => s !== 'NOT_CANDIDATE').map((s) => `pqp.kc.cert.trap.${s}`),
      ...GUIDANCE_CODES.map((c) => `pqp.kc.guide.${c}`),
      'pqp.kc.cutoffDays', 'pqp.kc.cutoffDays.one', 'pqp.kc.cutoffToday', 'pqp.kc.cutoffPassed', 'pqp.kc.cert.renewals',
    ]
    for (const k of keys) {
      expect(TR[k], k).toBeTruthy()
      expect(EN[k], k).toBeTruthy()
    }
  })
})

describe('rehber', () => {
  it('guidanceOf: tanınmayan kod GENERIC, geçersiz tarih null', () => {
    expect(guidanceOf(null)).toBeNull()
    expect(guidanceOf({ code: 'XYZ' }).code).toBe('GENERIC')
    expect(guidanceOf({ code: 'GTS_WE1' }).code).toBe('GENERIC')
    expect(guidanceOf({ code: 'GTS_WE_P256', cutoff: 'bad', cutoff_days_left: 19 })).toMatchObject({ cutoff: null, daysLeft: 19 })
  })
  it('ilk güvenli gün tonu ve metni: gün kala henüz güvenli değil, o gün ve sonrası yönlendirici (tehlike değil)', () => {
    expect(cutoffTone(null)).toBe('neutral')
    expect(cutoffTone(30)).toBe('warning')
    expect(cutoffTone(CUTOFF_DANGER_DAYS)).toBe('danger')
    expect(cutoffTone(1)).toBe('danger') // eski kesim günü (2027-01-11): yenileme hâlâ WE serisinden gelebilir
    expect(cutoffTone(0)).toBe('action')
    expect(cutoffTone(-3)).toBe('action')
    expect(cutoffDaysText(t, null)).toBeNull()
    expect(cutoffDaysText(t, 19)).toBe('henüz güvenli değil — 19 gün kaldı')
    expect(cutoffDaysText(t, 1)).toBe('henüz güvenli değil — yarından itibaren güvenli')
    expect(cutoffDaysText(t, 0)).toBe('bugünden itibaren güvenli — şimdi yenileyin')
    expect(cutoffDaysText(t, -2)).toBe('Kesim geçti — şimdi yenileyin')
    expect(cutoffDaysText(tOf(EN), -2)).toBe('Cut-off passed — renew now')
    expect(cutoffDaysText(tOf(EN), 0)).not.toMatch(/passed|geçti/)
  })
  it('guidanceText: WE1–WE5 sonraki ara sertifikaları + ilk güvenli günü söyler ("itibaren"), genel metin ham kod içermez', () => {
    const g = { code: 'GTS_WE_P256', cutoff: '2027-01-12', next: 'WE6–WE10' }
    const tr = guidanceText(t, g, () => '12 Ocak 2027')
    expect(tr).toContain('WE6–WE10')
    expect(tr).toContain('WE1–WE5')
    expect(tr).toContain('12 Ocak 2027 tarihinden itibaren')
    expect(tr).not.toMatch(/ya da sonrasında/)
    const en = guidanceText(tOf(EN), g, () => '12 January 2027')
    expect(en).toContain('from 12 January 2027 on')
    expect(en).not.toMatch(/on or after/)
    expect(guidanceText(tOf(EN), { code: 'GENERIC' })).not.toMatch(/GENERIC|pqp\./)
  })
})

const trapBlock = (over = {}) => ({
  status: 'ok', history_days: 180, candidates: 5, count: 2, unknown: 1, not_renewed: 2, not_latest: 0,
  by_issuer: [{ issuer: 'WE1', candidates: 4, traps: 2, guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19 } }],
  by_issuer_total: 3,
  top: [{ domain: 'a.example.com', port: 443, team_id: 1, team_name: 'Takım', tier: 1, issuer_cn: 'WE1',
    renewed_at: '2026-11-01T08:00:00Z', previous_not_after: '2026-12-01T00:00:00Z', not_after: '2027-02-01T00:00:00Z',
    guidance: { code: 'GTS_WE_P256' }, ssl_pinned: true }],
  top_total: 2, top_truncated: true,
  ...over,
})

describe('trapView', () => {
  it('blok yok → null; okunamadı → sayılar null (asla 0), liste yok, ton nötr', () => {
    expect(trapView({})).toBeNull()
    const v = trapView({ renewal_trap: trapBlock({ status: 'unavailable', count: 0, top: [{ domain: 'x' }] }) })
    expect(v).toMatchObject({ unavailable: true, count: null, unknown: null, notRenewed: null, tone: 'neutral' })
    expect(v.top).toEqual([])
    expect(v.byIssuer[0].traps).toBeNull()
  })
  it('ok: tuzak > 0 uyarı; aday 0 da nötr (asla yeşil değil); satır alanları', () => {
    const v = trapView({ renewal_trap: trapBlock() })
    expect(v).toMatchObject({ count: 2, tone: 'warning', byIssuerMore: 2, truncated: true })
    expect(v.top[0]).toMatchObject({ domain: 'a.example.com', pinned: true, renewedAt: '2026-11-01T08:00:00Z' })
    expect(trapView({ renewal_trap: trapBlock({ candidates: 0, count: 0 }) }).tone).toBe('neutral')
    expect(trapView({ renewal_trap: trapBlock({ candidates: 3, count: 0 }) }).tone).toBe('neutral')
  })
})

describe('pinnedView', () => {
  it('blok yok → null; satırlar', () => {
    expect(pinnedView({})).toBeNull()
    const v = pinnedView({ pinned_affected: { count: 1, top: [{ domain: 'p.example', chrome_p256_ca_link: 'ROOT' }], truncated: false } })
    expect(v).toMatchObject({ count: 1, truncated: false })
    expect(v.top[0]).toMatchObject({ domain: 'p.example', link: 'ROOT' })
  })
})

const lifeBlock = (over = {}) => ({
  status: 'ok', history_days: 180, history_readable: true, considered: 10, unknown: 2, excluded_private: 1, excluded_uploaded: 0,
  buckets: { le_47: 0, le_100: 2, le_200: 1, le_398: 5, over_398: 0 },
  regimes: [
    { key: 'r200', days: 200, from: '2026-03-15', in_force: true, fits: 3, over: 5 },
    { key: 'r100', days: 100, from: '2027-03-15', in_force: false, fits: 2, over: 6 },
    { key: 'r47', days: 47, from: '2029-03-15', in_force: false, fits: 0, over: 8 },
  ],
  cadence: { history: 6, validity: 2 },
  manual_likely: { count: 5, long_validity: 5, irregular: 1, no_history: 0 },
  workload: { current: 12, r200: 16, r100: 32, r47: 64, lower_bound: true },
  by_team: [{ team_id: 1, team_name: 'A', total: 6, unknown: 0, fits: { r200: 2, r100: 1, r47: 0 }, manual_likely: 3,
    workload: { current: 7, r200: 12, r100: 24, r47: 48 } },
  { team_id: 2, team_name: 'B', total: 2, unknown: 2, fits: { r200: 0, r100: 0, r47: 0 }, manual_likely: 0,
    workload: { current: 0, r200: 0, r100: 0, r47: 0 } }],
  top: [{ domain: 'm.example', port: 443, team_id: 1, team_name: 'A', tier: 2, validity_days: 397, bucket: 'le_398',
    cadence_days: 365, cadence_source: 'history', manual_reasons: ['LONG_VALIDITY', 'BOGUS'],
    renewals: { current: 1, r200: 2, r100: 4, r47: 8 } }],
  top_total: 5, top_truncated: false,
  ...over,
})

describe('lifetimeView / lifetimeTone', () => {
  it('blok yok → null', () => expect(lifetimeView({})).toBeNull())
  it('known = considered − unknown; iş yükü ve sığma sayıları; bilinmeyen takım satırı iş yükü yok (asla 0)', () => {
    const v = lifetimeView({ lifetime: lifeBlock() })
    expect(v).toMatchObject({ known: 8, lowerBound: true, partial: false })
    expect(v.workload).toEqual({ current: 12, r200: 16, r100: 32, r47: 64 })
    expect(v.regimes.find((r) => r.key === 'r100')).toMatchObject({ fits: 2, over: 6, inForce: false })
    expect(v.byTeam[1]).toMatchObject({ known: 0, workload: null, fits: null, lowerBound: true })
    expect(v.top[0].reasons).toEqual(['LONG_VALIDITY'])
    expect(v.top[0].renewals).toEqual({ current: 1, r200: 2, r100: 4, r47: 8 })
    expect(lifetimeTone(v)).toBe('warning')
  })
  it('yenileme haritası: sunucunun haritası okunur; sayı / dizi / boş → null (eski yanıt)', () => {
    expect(renewalsOf({ current: 0.9, r200: 2, r100: 4, r47: 8 })).toEqual({ current: 0.9, r200: 2, r100: 4, r47: 8 })
    expect(renewalsOf({ current: 3.2 })).toEqual({ current: 3.2, r200: null, r100: null, r47: null })
    expect(renewalsOf(1)).toBeNull()
    expect(renewalsOf([1, 2])).toBeNull()
    expect(renewalsOf({})).toBeNull()
    expect(renewalsOf(null)).toBeNull()
    expect(renewalsText(t, renewalsOf({ current: 0.9, r200: 2, r100: 4, r47: 8 })))
      .toBe('Yılda yenileme: bugün ~0.9 · 200 günle 2 · 100 günle 4 · 47 günle 8')
    expect(renewalsText(t, renewalsOf({ current: 3.2 }))).toContain('200 günle —')
    expect(renewalsText(t, null)).toBeNull()
  })
  it('hiç ölçülen yok → iş yükü / sığma / elle null, ton nötr (asla yeşil)', () => {
    const v = lifetimeView({ lifetime: lifeBlock({ considered: 3, unknown: 3 }) })
    expect(v.known).toBe(0)
    expect(v.workload).toBeNull()
    expect(v.regimes.every((r) => r.fits === null && r.over === null)).toBe(true)
    expect(v.manual.count).toBeNull()
    expect(lifetimeTone(v)).toBe('neutral')
  })
  it('hepsi 100 güne sığıyorsa bilgi tonu (yeşil değil)', () => {
    const regimes = lifeBlock().regimes.map((r) => ({ ...r, over: 0 }))
    expect(lifetimeTone(lifetimeView({ lifetime: lifeBlock({ regimes }) }))).toBe('info')
  })
  it('kısmi', () => expect(lifetimeView({ lifetime: lifeBlock({ status: 'partial' }) }).partial).toBe(true))
})

describe('rowBadges / parseInsight / insightView', () => {
  it('rowBadges: alan yoksa boş', () => {
    expect(rowBadges({})).toEqual({ trap: false, pinned: false, guidance: null, renewedAt: null })
    expect(rowBadges({ renewal_trap: true, renewed_at: '2026-11-01T00:00:00Z', ssl_pinned_affected: true, issuer_guidance: { code: 'GENERIC' } }))
      .toMatchObject({ trap: true, pinned: true, renewedAt: '2026-11-01T00:00:00Z', guidance: { code: 'GENERIC' } })
  })
  it('parseInsight: ok / notfound / unsupported / forbidden / failed', () => {
    expect(parseInsight({ success: true, data: { domain: 'x' } })).toEqual({ ok: true, data: { domain: 'x' } })
    expect(parseInsight({ success: false, status: 404, code: 'PQC_CERT_NOT_FOUND' }).kind).toBe('notfound')
    expect(parseInsight({ success: false, status: 404, code: 'NOT_FOUND' }).kind).toBe('unsupported')
    expect(parseInsight({ success: false, status: 405 }).kind).toBe('unsupported')
    expect(parseInsight({ success: false, status: 403 }).kind).toBe('forbidden')
    expect(parseInsight({ success: false, status: 0 }).kind).toBe('failed')
    expect(parseInsight({ success: false, status: 503 }).kind).toBe('failed')
  })
  it('insightView: aday değil + sabitleme yok + ömür bilinmiyor → null; yüklenen → null', () => {
    expect(insightView({ trap: { state: 'NOT_CANDIDATE' }, pinning: { affected: false }, lifetime: { known: false } })).toBeNull()
    expect(insightView({ uploaded: true, trap: { state: 'TRAP' } })).toBeNull()
    const v = insightView({ trap: { state: 'TRAP', renewed_at: '2026-11-01T00:00:00Z', guidance: { code: 'GTS_WE_P256' } },
      pinning: { pinned: true, affected: true },
      lifetime: { known: true, validity_days: 90, bucket: 'le_100', fits: { r200: true, r100: true, r47: false }, cadence_days: 60,
        cadence_source: 'history', manual_reasons: [], renewals: { current: 6.1, r200: 2, r100: 4, r47: 8 } } })
    expect(v.trap).toMatchObject({ state: 'TRAP', renewedAt: '2026-11-01T00:00:00Z' })
    expect(v.pinning).toEqual({ pinned: true })
    expect(v.lifetime.fits).toEqual({ r200: true, r100: true, r47: false })
    expect(v.lifetime.renewals).toEqual({ current: 6.1, r200: 2, r100: 4, r47: 8 })
  })
})

describe('regimeInForce', () => {
  it('Istanbul günü sınırları', () => {
    expect(regimeInForce('2026-03-14')).toBeNull()
    expect(regimeInForce('2026-03-15').key).toBe('r200')
    expect(regimeInForce('2027-03-15').key).toBe('r100')
    expect(regimeInForce('2029-03-15').key).toBe('r47')
    expect(regimeInForce(null)).toBeNull()
  })
})

describe('renewalSheets / presentationRenewal', () => {
  it('blok yok → sayfalar null', () => {
    expect(renewalSheets({}, t)).toMatchObject({ renewal: null, lifetime: null })
    expect(presentationRenewal({})).toBeNull()
  })
  it('bilinmeyen boş hücre (asla 0), ham anahtar yok, notlar sonda', () => {
    const s = renewalSheets({ renewal_trap: trapBlock(), lifetime: lifeBlock() }, t)
    expect(s.renewal).toHaveLength(2)
    expect(s.renewal[1][0]).toBe('a.example.com')
    expect(s.renewal[1][5]).toBe('2026-11-01')
    expect(s.renewal[1][9]).toBe(t('pqp.x.yes'))
    const teamB = s.lifetime.find((r) => r[0] === 'B')
    expect(teamB.slice(3)).toEqual(['', '', '', 0, '', '', '', ''])
    expect(s.lifetime.at(-1)[0]).toBe(t('pqp.kc.x.estimateNote'))
    expect(s.lifetime.some((r) => r[0] === t('pqp.kc.x.lowerBoundNote'))).toBe(true)
    expect(s.lifetime.flat().filter((c) => typeof c === 'string' && /pqp\.|undefined|NaN/.test(c))).toEqual([])
  })
  it('okunamayan tuzak satırı ve sunum modeli', () => {
    const s = renewalSheets({ renewal_trap: trapBlock({ status: 'unavailable' }) }, t)
    expect(s.renewal[1][0]).toContain('okunamadı')
    expect(presentationRenewal({ renewal_trap: trapBlock({ status: 'unavailable' }) })).toMatchObject({ traps: null, current: null })
    expect(presentationRenewal({ renewal_trap: trapBlock(), lifetime: lifeBlock() }))
      .toEqual({ traps: 2, current: 12, r100: 32, r47: 64, lowerBound: true })
  })
})
