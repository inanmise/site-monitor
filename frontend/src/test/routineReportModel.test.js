import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import * as M from '../components/oncallroutine/report/reportModel.js'
import { TR as tr } from '../i18n/tr.js'
import { EN as en } from '../i18n/en.js'

const SRC = readJavaMain('service/oncallroutine/OnCallRoutineReportCodes.java')

/** `public static final List<String> AD = List.of(...)` → dizgi listesi (sabit adları da çözer). */
function javaList(name) {
  const m = SRC.match(new RegExp(`List<String> ${name} = List\\.of\\(([\\s\\S]*?)\\);`))
  if (!m) throw new Error(`${name} yok`)
  return m[1].split(',').map((s) => s.trim()).filter(Boolean).map((tok) => {
    if (tok.startsWith('"')) return tok.slice(1, -1)
    const c = SRC.match(new RegExp(`String ${tok} = "([^"]+)"`))
    if (!c) throw new Error(`${tok} çözülemedi`)
    return c[1]
  })
}
function javaInt(name) {
  const m = SRC.match(new RegExp(`(?:int|long) ${name} = ([0-9_L* ]+);`))
  // eslint-disable-next-line no-new-func
  return Number(Function(`return ${m[1].replace(/_/g, '').replace(/L/g, '')}`)())
}

describe('sunucu sözleşmesi (OnCallRoutineReportCodes.java)', () => {
  it('listeler Java ile aynı', () => {
    expect([...M.TODAY_STATES]).toEqual(javaList('TODAY_STATES'))
    expect([...M.REVIEW_REASONS]).toEqual(javaList('REVIEW_REASONS'))
    expect([...M.MONTHLY_STATUSES]).toEqual(javaList('MONTHLY_STATUSES'))
    expect([...M.MONTHLY_REASONS]).toEqual(javaList('MONTHLY_REASONS'))
    expect([...M.RECIPIENT_SOURCES]).toEqual(javaList('RECIPIENT_SOURCES'))
    expect([...M.VERIFY_RESULTS]).toEqual(javaList('VERIFY_RESULTS'))
    expect(M.AUDIT_MAX_RANGE_DAYS).toBe(javaInt('AUDIT_MAX_RANGE_DAYS'))
    expect(M.VERIFY_MAX_BYTES).toBe(javaInt('VERIFY_MAX_BYTES'))
  })

  it('her kodun TR + EN metni var', () => {
    const keys = [
      ...M.TODAY_STATES.map((c) => `or.mgr.today.${c}`),
      ...M.REVIEW_REASONS.map((c) => `or.eff.reason.${c}`),
      ...M.MONTHLY_STATUSES.map((c) => `or.rep.monthly.status.${c}`),
      ...M.MONTHLY_REASONS.map((c) => `or.rep.monthly.reason.${c}`),
      ...M.RECIPIENT_SOURCES.map((c) => `or.rep.monthly.recipients.${c}`),
      ...M.VERIFY_RESULTS.map((c) => `or.verify.result.${c}`),
    ]
    for (const k of keys) {
      expect(tr[k], `tr ${k}`).toBeTruthy()
      expect(en[k], `en ${k}`).toBeTruthy()
    }
  })
})

describe('saf kurallar', () => {
  it('bilinmeyen hiçbir zaman yeşil değil', () => {
    expect(M.onTimeTone(null)).toBe('unknown')
    expect(M.onTimeTone(NaN)).toBe('unknown')
    expect(M.onTimeTone(95)).toBe('ok')
    expect(M.onTimeTone(80)).toBe('warn')
    expect(M.onTimeTone(10)).toBe('bad')
    expect(M.todayTone('XYZ')).toBe('unknown')
    expect(M.todayTone('UNKNOWN')).toBe('unknown')
    expect(M.todayTone('COMPLETED')).toBe('ok')
    expect(M.verifyTone(undefined)).toBe('warning')
    expect(M.verifyTone('MATCH')).toBe('success')
    expect(M.verifyTone('CHANGED')).toBe('danger')
    expect(M.verifyTone('DATA_MATCH')).toBe('info')
    expect(M.PDF_READ_NOTES).toEqual(['unreadable', 'busy'])
  })

  it('en kötü sıralama: bugün durumu, sonra uyum (bilinmeyen sona), sonra ad', () => {
    const rows = [
      { team_name: 'B', today: { state: 'COMPLETED' }, compliance: { on_time_pct: 50 } },
      { team_name: 'A', today: { state: 'OVERDUE' }, compliance: { on_time_pct: null } },
      { team_name: 'C', today: { state: 'OVERDUE' }, compliance: { on_time_pct: 20 } },
      { team_name: 'D', today: { state: 'WHAT' } },
    ]
    expect(M.sortTeams(rows).map((r) => r.team_name)).toEqual(['C', 'A', 'B', 'D'])
    expect(M.sortTeams(rows, 'on_time').map((r) => r.team_name)).toEqual(['C', 'B', 'A', 'D'])
    expect(M.sortTeams(rows, 'name').map((r) => r.team_name)).toEqual(['A', 'B', 'C', 'D'])
  })

  it('Türkçe katlamalı süzgeç', () => {
    const rows = [{ team_name: 'İnternet Şubesi' }, { team_name: 'Mobil' }]
    expect(M.filterTeams(rows, 'internet sube').map((r) => r.team_name)).toEqual(['İnternet Şubesi'])
    expect(M.filterTeams(rows, '')).toHaveLength(2)
  })

  it('yüzde metni ve fark', () => {
    expect(M.pctText(null)).toBe('—')
    expect(M.pctText(87.5, 'tr')).toBe('%87,5')
    expect(M.pctText(87.5, 'en')).toBe('87.5%')
    expect(M.deltaPoints(80, 75.55)).toBe(4.5)
    expect(M.deltaPoints(80, null)).toBeNull()
  })

  it('eğilim: veri olmayan hafta boşluk (asla 0)', () => {
    const bars = M.trendBars(['w1', 'w2', 'w3'], [
      { week: 'w1', on_time_pct: 100, settled: 5 },
      { week: 'w2', on_time_pct: 0, settled: 0 },
    ])
    expect(bars.map((b) => b.pct)).toEqual([100, null, null])
    expect(bars[0].height).toBe(1)
    expect(bars[1].height).toBeNull()
  })

  it('denetim izi aralık kuralları (366 gün, gelecek, sıra)', () => {
    expect(M.rangeProblems('2026-01-01', '2026-12-01', '2026-12-11')).toEqual({})
    expect(M.rangeProblems('2025-12-01', '2026-12-02', '2026-12-11').from).toBe('or.audit.err.tooLong')
    expect(M.rangeProblems('2026-12-05', '2026-12-01', '2026-12-11').from).toBe('or.audit.err.order')
    expect(M.rangeProblems('2026-12-01', '2026-12-12', '2026-12-11').to).toBe('or.audit.err.toFuture')
    expect(M.rangeProblems('', '2026-12-01', '2026-12-11').from).toBe('or.audit.err.fromMissing')
    for (const k of ['fromMissing', 'toMissing', 'toFuture', 'order', 'tooLong']) {
      expect(tr[`or.audit.err.${k}`]).toBeTruthy()
      expect(en[`or.audit.err.${k}`]).toBeTruthy()
    }
    expect(M.addDaysKey('2026-12-31', 1)).toBe('2027-01-01')
  })

  it('özet girdisi ve eski sunucu algısı', () => {
    expect(M.normalizeDigest('AB'.repeat(32))).toBe('ab'.repeat(32))
    expect(M.normalizeDigest('ab:'.repeat(31) + 'ab')).toBe('ab'.repeat(32))
    expect(M.normalizeDigest('xyz')).toBeNull()
    expect(M.knownReasons(['MOSTLY_SKIPPED', 'BOGUS'])).toEqual(['MOSTLY_SKIPPED'])
    expect(M.isUnsupported({ status: 405 })).toBe(true)
    expect(M.isUnsupported({ status: 404, code: 'NOT_FOUND' })).toBe(true)
    expect(M.isUnsupported({ status: 404, code: 'TEAM_NOT_FOUND' })).toBe(false)
    expect(M.isUnsupported({ status: 500 })).toBe(false)
  })
})
