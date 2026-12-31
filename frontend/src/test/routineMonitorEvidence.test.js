import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import {
  CHECK_PENDING, EVIDENCE_STATUSES, EVIDENCE_SUMMARY_MAX, MONITOR_TYPES, NO_AUTO_COMPLETE_TYPES, autoCompleteAllowed,
  evidenceBits, evidenceBy, evidenceStatus, evidenceTone, monitorRefKey, monitorState, monitorTarget, monitorTypeText,
  pendingKey, sameMonitor, signalsAtTick, taskMonitorOf, whenText,
} from '../components/oncallroutine/monitorEvidenceModel.js'

/**
 * Nöbet Rutinleri — izlemeye bağlı görev (N-B, 2026-12-25). Ön yüz listeleri sunucudaki TEK kaynakla aynıdır (Java kaynağı
 * okunur); saf yardımcılar bilinmeyeni asla yeşil / 0 göstermez.
 */

const REF_SRC = readJavaMain('service/oncallroutine/OnCallRoutineMonitorRef.java')
const EVIDENCE_SRC = readJavaMain('service/oncallroutine/OnCallRoutineEvidence.java')
const NOC_SRC = readJavaMain('service/noc/NocType.java')
const CHECKS_SRC = readJavaMain('controller/OnCallRoutineMonitorChecks.java')
const MON_EVIDENCE_SRC = readJavaMain('service/oncallroutine/OnCallRoutineMonitorEvidence.java')

function javaList(src, name) {
  const m = new RegExp(`(?<![A-Za-z0-9_])${name}\\s*=\\s*List\\.of\\(([^;]*)\\);`).exec(src)
  if (!m) throw new Error(`${name} = List.of(…) yok`)
  return [...m[1].matchAll(/"([^"]*)"/g)].map((x) => x[1])
}

const t = (key, ...args) => {
  const v = EN[key]
  if (typeof v === 'function') return v(...args)
  if (typeof v === 'string') return args.reduce((s, a, i) => s.replace(`{${i}}`, a), v)
  return key
}

describe('sunucu sözleşmesi', () => {
  it('MONITOR_TYPES = NocType sabitleri (küçük harf, sıra dahil)', () => {
    const enumNames = [...NOC_SRC.matchAll(/^ {4}([A-Z]+)\(/gm)].map((m) => m[1].toLowerCase())
    expect(enumNames.length).toBe(12)
    expect([...MONITOR_TYPES]).toEqual(enumNames)
    expect(REF_SRC).toMatch(/TYPES = typeKeys\(\)/)
  })

  it('NO_AUTO_COMPLETE_TYPES, EVIDENCE_STATUSES ve SUMMARY_MAX Java ile aynı', () => {
    expect([...NO_AUTO_COMPLETE_TYPES]).toEqual(javaList(REF_SRC, 'NO_AUTO_COMPLETE_TYPES'))
    expect([...EVIDENCE_STATUSES]).toEqual(javaList(EVIDENCE_SRC, 'STATUSES'))
    const max = /SUMMARY_MAX\s*=\s*(\d+)/.exec(EVIDENCE_SRC)
    expect(Number(max[1])).toBe(EVIDENCE_SUMMARY_MAX)
  })

  it('sunucunun her pending nedeni ön yüzde tanınır ve TR + EN metni var', () => {
    const fromChecks = [...CHECKS_SRC.matchAll(/Outcome\.pending\("([a-z_]+)"\)/g)].map((m) => m[1])
    const fromEvidence = [...MON_EVIDENCE_SRC.matchAll(/pending\("([a-z_]+)"\)|"(no_result|unavailable|queued|skipped)"/g)]
      .map((m) => m[1] || m[2]).filter(Boolean)
    for (const r of new Set([...fromChecks, ...fromEvidence])) expect(CHECK_PENDING).toContain(r)
    for (const r of CHECK_PENDING) {
      expect(typeof TR[`or.mon.pending.${r}`]).toBe('string')
      expect(typeof EN[`or.mon.pending.${r}`]).toBe('string')
    }
  })

  it('her kanıt durumunun TR + EN metni var', () => {
    for (const s of EVIDENCE_STATUSES) {
      expect(TR[`or.mon.status.${s}`]).toBeTruthy()
      expect(EN[`or.mon.status.${s}`]).toBeTruthy()
    }
  })
})

describe('kanıt durumu ve tonu', () => {
  it('yalnız up yeşil; bilinmeyen / tanınmayan / boş nötr', () => {
    expect(evidenceTone({ status: 'up' })).toBe('ok')
    expect(evidenceTone({ status: 'down' })).toBe('bad')
    expect(evidenceTone({ status: 'warn' })).toBe('warn')
    expect(evidenceTone({ status: 'unknown' })).toBe('neutral')
    expect(evidenceTone({ status: 'UP' })).toBe('neutral')
    expect(evidenceTone(null)).toBe('neutral')
    expect(evidenceStatus({ status: 'garip' })).toBe('unknown')
    expect(evidenceStatus(undefined)).toBe('unknown')
    expect(evidenceStatus({ status: 'down' })).toBe('down')
  })

  it('kim: otomatik → SiteMonitor (otomatik), aksi halde kişinin adı', () => {
    expect(evidenceBy({ auto: true, by_name: 'X' }, t)).toBe(EN['or.mon.byAuto'])
    expect(evidenceBy({ by_name: '  Ayşe Yılmaz  ' }, t)).toBe('Ayşe Yılmaz')
    expect(evidenceBy({ by_name: '   ' }, t)).toBeNull()
    expect(evidenceBy(null, t)).toBeNull()
  })

  it('ayrıntı parçaları yalnız gelen sayısal alanlar; satır verisi yok, gizli kanıtta hiç yok', () => {
    expect(evidenceBits({ response_ms: 120 }, t)).toHaveLength(1)
    expect(evidenceBits({ days_left: -3 }, t)[0]).toBe(t('or.mon.bit.expiredDays', 3))
    expect(evidenceBits({ days_left: 12 }, t)[0]).toBe(t('or.mon.bit.daysLeft', 12))
    expect(evidenceBits({ row_count: 5, row_count_capped: true }, t)[0]).toBe(t('or.mon.bit.rowsCapped', 5))
    expect(evidenceBits({ rules_passed: 1, rules_total: 0 }, t)).toEqual([])
    expect(evidenceBits({ rules_passed: 1, rules_total: 2 }, t)).toEqual([t('or.mon.bit.rules', 1, 2)])
    expect(evidenceBits({ response_ms: '120' }, t)).toEqual([])
    expect(evidenceBits({ hidden: true, response_ms: 5 }, t)).toEqual([])
    expect(evidenceBits({ rows: [{ a: 1 }] }, t)).toEqual([])
  })
})

describe('izleme bağı', () => {
  it('durum sırası: okunamadı > silinmiş > gizli > duraklatılmış > görünür', () => {
    expect(monitorState(null)).toBeNull()
    expect(monitorState({ unavailable: true, missing: true })).toBe('unavailable')
    expect(monitorState({ missing: true, hidden: true })).toBe('missing')
    expect(monitorState({ hidden: true })).toBe('hidden')
    expect(monitorState({ active: false, type: 'http', id: 1 })).toBe('paused')
    expect(monitorState({ active: true, type: 'http', id: 1 })).toBe('visible')
  })

  it('gidilecek yer: türün sekmesi + izleme; sertifika panoda pencere; gizli / silinmiş hiçbir yere', () => {
    expect(monitorTarget({ type: 'heartbeat', id: 5, active: true })).toEqual({ tab: 'heartbeat', params: { monitor: '5' } })
    expect(monitorTarget({ type: 'ssl', id: 3, target: 'a.example.com' }))
      .toEqual({ tab: 'dashboard', params: { domain: 'a.example.com', open: 'cert' } })
    expect(monitorTarget({ type: 'ssl', id: 3 })).toBeNull()
    expect(monitorTarget({ hidden: true, type: 'http', id: 1 })).toBeNull()
    expect(monitorTarget({ missing: true, type: 'http', id: 1 })).toBeNull()
    expect(monitorTarget({ type: 'bilinmeyen', id: 1 })).toBeNull()
  })

  it('tür adı Alarm Geçmişi adlarından (SSL = sertifika), bilinmeyen tür genel ad', () => {
    expect(monitorTypeText(t, 'ssl')).toBe(EN['alh.mtype.cert'])
    expect(monitorTypeText(t, 'dbquery')).toBe(EN['alh.mtype.dbquery'])
    expect(monitorTypeText(t, 'x')).toBe(EN['or.pm.monitorGeneric'])
    for (const type of MONITOR_TYPES) {
      const key = `alh.mtype.${type === 'ssl' ? 'cert' : type}`
      expect(EN[key]).toBeTruthy()
      expect(TR[key]).toBeTruthy()
    }
  })

  it('otomatik tamamlama: sertifika hariç her tür', () => {
    for (const type of MONITOR_TYPES) expect(autoCompleteAllowed(type)).toBe(type !== 'ssl')
    expect(autoCompleteAllowed('x')).toBe(false)
  })

  it('şablon bağı esnek okunur (sunucunun lenient kuralı)', () => {
    expect(taskMonitorOf({ monitor: { type: ' HTTP ', id: '9' } })).toEqual({ type: 'http', id: 9 })
    expect(taskMonitorOf({ monitor: { type: 'heartbeat', id: 5, auto_complete: true } }))
      .toEqual({ type: 'heartbeat', id: 5, auto_complete: true })
    expect(taskMonitorOf({ monitor: { type: 'ssl', id: 5, auto_complete: true } })).toEqual({ type: 'ssl', id: 5 })
    expect(taskMonitorOf({ monitor: { type: 'http', id: 0 } })).toBeNull()
    expect(taskMonitorOf({ monitor: { type: 'http', id: 1.5 } })).toBeNull()
    expect(taskMonitorOf({ monitor: { type: 'http', id: '9a' } })).toBeNull()
    expect(taskMonitorOf({ monitor: { type: 'nope', id: 2 } })).toBeNull()
    expect(taskMonitorOf({})).toBeNull()
    expect(sameMonitor({ type: 'http', id: 9 }, { type: 'http', id: '9', auto_complete: true })).toBe(true)
    expect(sameMonitor({ type: 'http', id: 9 }, { type: 'ping', id: 9 })).toBe(false)
    expect(monitorRefKey({ type: 'dbquery', id: 4 })).toBe('dbquery:4')
    expect(monitorRefKey(null)).toBe('')
  })
})

describe('işaretleme anındaki sayaçlar', () => {
  it('gizli listeye girmez, okunamayan "—" (asla 0), kısmi "≥ n"', () => {
    const out = signalsAtTick([
      { key: 'open_alerts', value: 3 },
      { key: 'down_monitors', unknown: true },
      { key: 'expiring_certs', value: 0 },
      { key: 'open_incidents', value: 2, partial: true },
      { key: 'stale_monitors', hidden: true, value: 9 },
      { key: 'overdue_actions', value: '4' },
      null,
    ])
    expect(out).toEqual([
      { key: 'open_alerts', text: '3', unknown: false },
      { key: 'down_monitors', text: '—', unknown: true },
      { key: 'expiring_certs', text: '0', unknown: false },
      { key: 'open_incidents', text: '≥ 2', unknown: false },
      { key: 'overdue_actions', text: '—', unknown: true },
    ])
    expect(signalsAtTick(null)).toEqual([])
  })
})

describe('yardımcılar', () => {
  it('saat: bugün HH:mm, başka gün dd.MM HH:mm (İstanbul), okunamayan null', () => {
    expect(whenText('2026-12-25T06:30:00Z', '2026-12-25')).toBe('09:30')
    expect(whenText('2026-12-24T22:15:00', '2026-12-25')).toBe('01:15')
    expect(whenText('2026-12-23T06:30:00Z', '2026-12-25')).toBe('23.12 09:30')
    expect(whenText('bozuk', '2026-12-25')).toBeNull()
    expect(whenText(null, '2026-12-25')).toBeNull()
  })

  it('pending anahtarı tanınmayan nedende no_result', () => {
    expect(pendingKey('queued')).toBe('or.mon.pending.queued')
    expect(pendingKey('???')).toBe('or.mon.pending.no_result')
  })
})
