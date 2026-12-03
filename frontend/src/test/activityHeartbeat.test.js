import { describe, it, expect } from 'vitest'
import { EN } from '../i18n/en.js'
import {
  CHECK_TYPE_OF, activityFailed, relatedApplies, rowHealth, rowReason, rowCheckedAt, pseudoCheck, measuresOf,
} from '../components/activity/detail/activityDetailModel.js'
import { TYPE_KEYS, reasonLabel } from '../components/activity/activityModel.js'
import { REASON_CODES } from '../components/activity/ActivityFilterBar.jsx'
import { REASON_CODES as HB_REASON_CODES } from '../components/heartbeat/heartbeatModel.js'

/**
 * Etkinlik kaydı — Nabız İzleme satırları (12. tür, 2026-11-26). Nabız olayının "denetim satırı" bir SİNYALDİR
 * (`signal`, `received_at`, `exit_code`, `run_id`, `message`); başlama sinyali ve bilinmeyen sinyal ASLA "sağlıklı"
 * değildir; neden kodları sunucunun `HB_LATE` / `HB_FAIL` / `HB_OVERRUN` adlarıdır ve süzgeçte metinle görünür.
 */
const t = (k, ...a) => (EN[k] ?? k).replace(/\{(\d)\}/g, (_, i) => String(a[Number(i)]))

describe('etkinlik — nabız türü kayıtları', () => {
  it('tür listesinde, denetim türü eşlemesinde ve neden süzgecinde', () => {
    expect(TYPE_KEYS).toContain('HEARTBEAT')
    expect(CHECK_TYPE_OF.HEARTBEAT).toBe('heartbeat')
    for (const c of HB_REASON_CODES) {
      expect(REASON_CODES).toContain(c)
      expect(reasonLabel(c, t)).not.toBe(c)
    }
    expect(reasonLabel('HB_FAIL', t)).toBe('The job reported a failure')
  })
})

describe('etkinlik — nabız satır sağlığı (unknown asla yeşil değil)', () => {
  it.each([
    [{ signal: 'SUCCESS' }, 'up'],
    [{ signal: 'success', late: true }, 'warn'],
    [{ signal: 'SUCCESS', ok: false }, 'down'],
    [{ signal: 'FAIL', exit_code: 3 }, 'down'],
    [{ signal: 'MISSED' }, 'down'],
    [{ signal: 'OVERRUN' }, 'down'],
    [{ signal: 'START' }, 'unknown'],
    [{ signal: 'PING' }, 'unknown'],
    [{}, 'unknown'],
    [null, 'unknown'],
  ])('%j → %s', (row, want) => {
    expect(rowHealth('heartbeat', row)).toBe(want)
  })
})

describe('etkinlik — nabız nedeni, sahte satır, ölçüler, zaman', () => {
  it('neden: sunucu kodu önce, yoksa sinyalden türetilir; ileti eklenir; zamanında başarıda neden yok', () => {
    expect(rowReason('heartbeat', { signal: 'SUCCESS' }, null, t)).toBeNull()
    const fail = rowReason('heartbeat', { signal: 'FAIL', message: 'ORA-01555: snapshot too old\nayrıntı' }, null, t)
    expect(fail).toMatchObject({ code: 'HB_FAIL', tone: 'danger' })
    expect(fail.short).toBe('The job reported a failure · ORA-01555: snapshot too old')
    expect(rowReason('heartbeat', { signal: 'MISSED' }, null, t)).toMatchObject({ code: 'HB_LATE', short: 'Signal late or missed' })
    expect(rowReason('heartbeat', { signal: 'SUCCESS', late: true }, null, t)).toMatchObject({ code: 'HB_LATE', tone: 'warning' })
    expect(rowReason('heartbeat', { signal: 'OVERRUN', failure_reason: 'HB_OVERRUN' }, null, t)).toMatchObject({ code: 'HB_OVERRUN' })
    // Bilinmeyen kod ham kod olarak kalır (anahtar asla gösterilmez)
    expect(rowReason('heartbeat', { signal: 'FAIL', failure_reason: 'HB_NEW' }, null, t).short).toBe('HB_NEW')
  })

  it('denetim satırı yokken: sunucunun WARNING satırı HB_FAIL / HB_OVERRUN ise başarısız (sahte satır sinyale döner); HB_LATE değil', () => {
    const act = (over) => ({ action: 'SCHEDULED_CHECK', monitor_type: 'HEARTBEAT', result_status: 'WARNING', activity_time: '2026-11-26T09:00:00', ...over })
    expect(activityFailed(act({ failure_reason: 'HB_FAIL' }))).toBe(true)
    expect(activityFailed(act({ failure_reason: 'HB_OVERRUN' }))).toBe(true)
    // HB_LATE hem kaçırılan sinyal hem geç gelen başarı olabilir → satırsız "başarısız" denmez
    expect(activityFailed(act({ failure_reason: 'HB_LATE' }))).toBe(false)
    expect(activityFailed(act({ result_status: 'SUCCESS' }))).toBe(false)
    const fail = pseudoCheck('heartbeat', act({ failure_reason: 'HB_FAIL', error_message: 'exit 3' }))
    expect(fail).toMatchObject({ pseudo: true, signal: 'FAIL', message: 'exit 3', received_at: '2026-11-26T09:00:00' })
    expect(rowHealth('heartbeat', fail)).toBe('down')
    expect(pseudoCheck('heartbeat', act({ failure_reason: 'HB_OVERRUN' }))).toMatchObject({ signal: 'OVERRUN' })
    expect(pseudoCheck('heartbeat', act({ failure_reason: 'HB_LATE' }))).toBeNull()
    // Sunucu ileride ERROR yazarsa da sinyal kodu doğru çevrilir
    expect(pseudoCheck('heartbeat', act({ result_status: 'ERROR', failure_reason: 'HB_LATE' }))).toMatchObject({ signal: 'MISSED' })
    expect(pseudoCheck('heartbeat', act({ result_status: 'ERROR' })).signal).toBeNull()
  })

  it('ölçüler: sinyal adı, çıkış kodu (0 da), çalışma kimliği; boşlar yazılmaz', () => {
    const m = measuresOf('heartbeat', { signal: 'FAIL', exit_code: 0, run_id: 'run-2026-11-26-01' }, t)
    const by = Object.fromEntries(m.map((x) => [x.key, x]))
    expect(by.signal.value).toBe('Failure')
    expect(by.exitCode).toMatchObject({ value: '0', mono: true })
    expect(by.runId).toMatchObject({ value: 'run-2026-11-26-01', mono: true })
    const bare = measuresOf('heartbeat', { signal: 'WHO' }, t)
    expect(bare.find((x) => x.key === 'signal').value).toBe('WHO')
    expect(bare.find((x) => x.key === 'exitCode')).toBeUndefined()
    expect(bare.find((x) => x.key === 'runId')).toBeUndefined()
  })

  it('zaman: denetim zamanı yoksa sinyalin alındığı an', () => {
    expect(rowCheckedAt({ received_at: '2026-11-26T09:00:00' })).toBe('2026-11-26T09:00:00')
    expect(rowCheckedAt({ checked_at: '2026-11-26T08:00:00', received_at: '2026-11-26T09:00:00' })).toBe('2026-11-26T08:00:00')
  })
})

describe('etkinlik — kök neden paneli nabız türüne uymaz', () => {
  it('HEARTBEAT (her yazımla) hariç her tür için panel çizilir', () => {
    expect(relatedApplies('HEARTBEAT')).toBe(false)
    expect(relatedApplies('heartbeat')).toBe(false)
    for (const t of ['PING', 'HTTP', 'SCRIPTED', 'DBQUERY', 'CERT', null, undefined]) expect(relatedApplies(t)).toBe(true)
  })
})
