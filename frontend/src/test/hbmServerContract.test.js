import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import {
  STATES, SIGNALS, OUTCOMES, PROBLEMS, ERROR_CODES, REASON_CODES, GRACE_MIN, GRACE_MAX, GRACE_DEFAULT, RUNTIME_MIN, RUNTIME_MAX,
  MAX_SOURCES, NAME_MAX, PURPOSE_MAX, OVERLAP_OPTIONS, MIN_INTERVAL, DEFAULT_INTERVAL, KEY_HEADER,
  stateLabelKey, signalLabelKey, outcomeLabelKey, errorTextKey,
  REJECTION_REASONS, SIGNAL_REASONS, MIN_RUNTIME_MIN, MIN_RUNTIME_MAX, rejectionReasonKey, rejectionFixKey, signalReasonKey,
} from '../components/heartbeat/heartbeatModel.js'
import { QS_STEPS, QS_PRESETS } from '../components/heartbeat/quick/quickSetupModel.js'
import { SKIP_REASONS, WARN_CODES, RUN_STATUSES } from '../components/heartbeat/quick/crontabImportModel.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Nabız izleme (12. tür, 2026-11-26) — ön yüz sabitleri SUNUCUNUN kalıcı adlarıyla aynı mı? Java kaynağı OKUNUR: sunucuda bir
 * durum / sinyal / sonuç / hata kodu eklenir ya da sınır değişirse bu kapı kırmızı olur (ham kod ekrana düşmesin, eşik ayrışmasın).
 * Her kodun TR + EN metni de burada denetlenir (`hbm.state.*`, `hbm.signal.*`, `hbm.outcome.*`, `hbm.err.*`, `hbm.fail.*`).
 */
const evaluator = readJavaMain('service/heartbeat/HeartbeatEvaluator.java')
const alarmText = readJavaMain('service/heartbeat/HeartbeatAlarmText.java')
const ingest = readJavaMain('service/heartbeat/HeartbeatIngestService.java')
const model = readJavaMain('model/HeartbeatMonitor.java')
const ctl = readJavaMain('controller/MonitoringController.java')
const ping = readJavaMain('controller/HeartbeatPingController.java')
const reveal = readJavaMain('controller/HeartbeatKeyRevealController.java')

const listOf = (src, name) => {
  const m = new RegExp(`${name}\\s*=\\s*List\\.of\\(([^)]*)\\)`).exec(src)
  expect(m, `${name} bulunamadı`).toBeTruthy()
  return [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1])
}
const intOf = (src, name) => {
  const m = new RegExp(`\\b${name}\\s*=\\s*([\\d_ *]+)[,;]`).exec(src)
  expect(m, `${name} bulunamadı`).toBeTruthy()
  // `7 * 24 * 3600` gibi çarpımlar da okunur (yalnız rakam, alt çizgi, boşluk ve `*`)
  return m[1].split('*').map((p) => Number(p.replace(/[_\s]/g, ''))).reduce((a, b) => a * b, 1)
}

describe('nabız — sunucu sözleşmesi (Java kaynağı okunur)', () => {
  it('durum, sinyal ve sonuç listeleri HeartbeatEvaluator ile AYNI (aynı sıra)', () => {
    expect([...STATES]).toEqual(listOf(evaluator, 'STATES'))
    expect([...SIGNALS]).toEqual(listOf(evaluator, 'SIGNALS'))
    expect([...OUTCOMES]).toEqual(listOf(evaluator, 'OUTCOMES'))
  })

  it('sorun kodları (problems[]) sunucunun PROBLEM_* sabitleri', () => {
    const java = [...evaluator.matchAll(/PROBLEM_[A-Z]+\s*=\s*"([A-Z]+)"/g)].map((m) => m[1])
    expect([...PROBLEMS].sort()).toEqual([...new Set(java)].sort())
  })

  it('etkinlik neden kodları HeartbeatAlarmText.CODE_* ile aynı', () => {
    const java = [...alarmText.matchAll(/CODE_[A-Z]+\s*=\s*"(HB_[A-Z]+)"/g)].map((m) => m[1])
    expect([...REASON_CODES].sort()).toEqual([...new Set(java)].sort())
  })

  it('her uç hata kodu sunucuda tanımlı (alım ucu + anahtar uçları) — hayalet kod yok', () => {
    const javaCodes = new Set([...`${ingest}\n${ctl}\n${reveal}`.matchAll(/"(HEARTBEAT_[A-Z_]+)"/g)].map((m) => m[1]))
    for (const c of ERROR_CODES) expect(javaCodes.has(c), `${c} sunucuda yok`).toBe(true)
    // alım ucunun tüm HEARTBEAT_* kodları istemcide açıklanır (ham kod ekrana düşmez)
    const ingestCodes = [...ingest.matchAll(/CODE_[A-Z_]+\s*=\s*"(HEARTBEAT_[A-Z_]+)"/g)].map((m) => m[1])
    expect(ingestCodes.length).toBeGreaterThanOrEqual(6)
    for (const c of ingestCodes) expect(ERROR_CODES, c).toContain(c)
  })

  it('sınırlar sunucuyla aynı: tolerans, en uzun çalışma, aralık, ad / amaç uzunluğu, kaynak sayısı, örtüşme seçenekleri', () => {
    expect(GRACE_MIN).toBe(intOf(model, 'MIN_GRACE_SECONDS'))
    expect(GRACE_MAX).toBe(intOf(model, 'MAX_GRACE_SECONDS'))
    expect(GRACE_DEFAULT).toBe(intOf(model, 'DEFAULT_GRACE_SECONDS'))
    expect(RUNTIME_MIN).toBe(intOf(model, 'MIN_RUNTIME_SECONDS'))
    expect(RUNTIME_MAX).toBe(intOf(model, 'MAX_RUNTIME_SECONDS'))
    expect(MIN_INTERVAL).toBe(intOf(model, 'MIN_INTERVAL_SECONDS'))
    expect(DEFAULT_INTERVAL).toBe(intOf(model, 'DEFAULT_INTERVAL_SECONDS'))
    expect(NAME_MAX).toBe(intOf(ctl, 'HB_NAME_MAX'))
    expect(PURPOSE_MAX).toBe(intOf(ctl, 'HB_PURPOSE_MAX'))
    expect(MAX_SOURCES).toBe(intOf(ctl, 'HB_SOURCES_MAX'))
    const overlap = /HB_OVERLAP_MINUTES\s*=\s*List\.of\(([^)]*)\)/.exec(ctl)[1].split(',').map((s) => Number(s.trim()))
    expect([...OVERLAP_OPTIONS]).toEqual(overlap)
  })

  it('anahtar başlığı ve sinyal yolu sunucuyla aynı', () => {
    expect(ping).toContain(`"${KEY_HEADER}"`)
    expect(/PATH\s*=\s*"\/api\/public\/heartbeat"/.test(ping)).toBe(true)
  })
})

describe('nabız — her kodun TR + EN metni var (ham kod gösterilmez)', () => {
  const both = (key) => {
    expect(TR[key], `TR ${key}`).toBeTruthy()
    expect(EN[key], `EN ${key}`).toBeTruthy()
  }
  it('durum / sinyal / sonuç / hata / neden etiketleri', () => {
    for (const s of STATES) both(stateLabelKey({ state: s, active: true }))
    for (const s of SIGNALS) both(signalLabelKey(s))
    for (const o of OUTCOMES) both(outcomeLabelKey(o))
    for (const c of ERROR_CODES) both(errorTextKey(c))
    for (const c of REASON_CODES) both(`hbm.fail.${c}`)
    for (const k of ['hbm.stateUnknown', 'hbm.signalUnknown', 'hbm.outcomeUnknown']) both(k)
  })
  it('bilinmeyen kod bilinmeyen etiketine düşer (asla ham kod / anahtar değil)', () => {
    expect(stateLabelKey({ state: 'BOGUS', active: true })).toBe('hbm.stateUnknown')
    expect(stateLabelKey({ state: 'UP', active: false })).toBe('hbm.state.PAUSED')
    expect(signalLabelKey('PING')).toBe('hbm.signalUnknown')
    expect(outcomeLabelKey('skipped')).toBe('hbm.outcomeUnknown')
    expect(outcomeLabelKey('failed')).toBe('hbm.outcome.jobFail')
    expect(errorTextKey('NOPE')).toBeNull()
  })
})

/* ── H1 (2026-12-25): reddedilen istekler, "çok kısa bitti", hızlı kurulum ve crontab içe aktarma ── */
describe('nabız H1 — sunucu sözleşmesi ve metinler', () => {
  const recorder = readJavaMain('service/heartbeat/HeartbeatRejectionRecorder.java')
  const event = readJavaMain('model/HeartbeatEvent.java')
  const both = (key) => {
    expect(TR[key], `TR ${key}`).toBeTruthy()
    expect(EN[key], `EN ${key}`).toBeTruthy()
  }

  it('reddedilen istek gerekçeleri HeartbeatRejectionRecorder.REASONS ile AYNI (aynı sıra)', () => {
    // REASONS sabit ADLARIYLA yazılır (`List.of(REASON_KEY_MISSING, …)`): önce her adın değeri çözülür.
    const consts = Object.fromEntries([...recorder.matchAll(/\b(REASON_[A-Z_]+)\s*=\s*"([A-Z_]+)"/g)].map((m) => [m[1], m[2]]))
    const names = /REASONS\s*=\s*List\.of\(([^)]*)\)/.exec(recorder)[1].split(',').map((x) => x.trim()).filter(Boolean)
    expect(names.length).toBeGreaterThan(0)
    expect([...REJECTION_REASONS]).toEqual(names.map((n) => consts[n]))
    expect(intOf(recorder, 'KEEP')).toBe(20)
  })

  it('sinyal gerekçeleri ve "çok kısa bitti" sınırları sunucuyla aynı', () => {
    const java = [...event.matchAll(/\bREASON_[A-Z_]+\s*=\s*"([A-Z_]+)"/g)].map((m) => m[1])
    expect([...SIGNAL_REASONS].sort()).toEqual([...new Set(java)].sort())
    expect(MIN_RUNTIME_MIN).toBe(intOf(model, 'MIN_SHORT_RUN_SECONDS'))
    expect(MIN_RUNTIME_MAX).toBe(intOf(model, 'MAX_SHORT_RUN_SECONDS'))
  })

  it('her gerekçe ve dinamik anahtar ailesinin TR + EN metni var', () => {
    for (const r of REJECTION_REASONS) { both(rejectionReasonKey(r)); both(rejectionFixKey(r)) }
    both(rejectionReasonKey('BOGUS')); both(rejectionFixKey('BOGUS'))
    expect(rejectionReasonKey('BOGUS')).toBe('hbm.rej.reason.other')
    for (const r of SIGNAL_REASONS) both(signalReasonKey(r))
    expect(signalReasonKey('BOGUS')).toBeNull()
    for (const s of QS_STEPS) { both(`hbm.qs.step.${s}`); both(`hbm.qs.stepHint.${s}`) }
    for (const p of QS_PRESETS) { both(`hbm.qs.preset.${p}`); both(`hbm.qs.presetHint.${p}`) }
    for (const r of SKIP_REASONS) both(`hbm.ct.skip.${r}`)
    for (const w of WARN_CODES) both(`hbm.ct.warn.${w}`)
    for (const s of RUN_STATUSES) both(`hbm.ct.status.${s}`)
    for (const c of ['TOO_LARGE', 'TOO_MANY_LINES', 'EMPTY', 'NONE', 'READ']) both(`hbm.ct.input.${c}`)
  })
})
