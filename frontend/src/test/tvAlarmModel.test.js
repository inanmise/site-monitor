import { describe, expect, it } from 'vitest'
import {
  TV_ALARM_ENTRIES_MAX, TV_ALARM_MAX, dismissAlarm, emptyAlarmState, knownAnswer, listed, stepAlarms, visibleAlarms,
} from '../components/mydash/tvAlarmModel.js'

/* TV modu "yeni kritik alarm" şeridi — saf model (P-D, 2026-12-25). */

const item = (id, over = {}) => ({
  id, domain: `host-${id}.example.com`, alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL',
  created_at: `2026-12-25T08:${String(id).padStart(2, '0')}:00`, acknowledged: false, ...over,
})
const answer = (tabs, over = {}) => ({ tabs, total: 0, sampled: false, visible: true, ...over })
const tab = (items, count = items.length) => ({ count, unacked: count, items })

function run(...answers) {
  let st = emptyAlarmState()
  const fresh = []
  for (const a of answers) {
    const r = stepAlarms(st, a)
    st = r.state
    fresh.push(r.fresh)
  }
  return { st, fresh }
}

describe('tvAlarmModel — bilinen yanıt', () => {
  it('görünmeyen / biçimsiz / boş yanıt bilinmez', () => {
    expect(knownAnswer(null)).toBe(false)
    expect(knownAnswer({ tabs: {}, visible: false })).toBe(false)
    expect(knownAnswer({ visible: true })).toBe(false)
    expect(knownAnswer(answer({}))).toBe(true)
  })

  it('bilinmeyen yanıt durumu hiç değiştirmez (aynı nesne)', () => {
    const st = emptyAlarmState()
    for (const a of [null, undefined, { visible: false, tabs: {} }, { visible: true }]) {
      const r = stepAlarms(st, a)
      expect(r.state).toBe(st)
      expect(r.fresh).toEqual([])
    }
  })

  it('listed: kimlik tekil, tür listesinin tam olup olmadığı', () => {
    const { items, families } = listed(answer({ http: tab([item(1), item(2)], 5), ping: tab([item(2), item(3)]) }))
    expect(items.map((x) => x.item.id)).toEqual([1, 2, 3])
    expect(families.http.complete).toBe(false)
    expect(families.ping.complete).toBe(true)
  })
})

describe('tvAlarmModel — taban çizgisi', () => {
  it('ilk bilinen yanıt asla uyarmaz (sayfa açılırken açık kritik alarmlar şeride girmez)', () => {
    const { st, fresh } = run(answer({ http: tab([item(1), item(2)]) }))
    expect(st.ready).toBe(true)
    expect(st.entries).toEqual([])
    expect(fresh[0]).toEqual([])
  })

  it('bilinmeyen yanıttan sonra gelen ilk bilinen yanıt da tabandır', () => {
    const { st } = run(null, { visible: false, tabs: {} }, answer({ http: tab([item(1)]) }))
    expect(st.entries).toEqual([])
    expect(st.ready).toBe(true)
  })

  it('tabandan sonra açılan YENİ kritik alarm girer, varlığını koruyan eski alarm girmez', () => {
    const { st, fresh } = run(
      answer({ http: tab([item(1)]) }),
      answer({ http: tab([item(5), item(1)]) }),
    )
    expect(fresh[1]).toEqual([5])
    expect(st.entries.map((e) => e.id)).toEqual([5])
    expect(st.entries[0]).toMatchObject({ domain: 'host-5.example.com', alertType: 'HTTP_DOWN', level: 'CRITICAL', family: 'http' })
  })

  it('taban boşsa (hiç açık alarm yoktu) her yeni kritik / yüksek girer', () => {
    const { st } = run(answer({}), answer({ ping: tab([item(3, { alert_level: 'HIGH', alert_type: 'PING_DOWN' })]) }))
    expect(st.entries.map((e) => e.level)).toEqual(['HIGH'])
  })

  it('kırpılmış listede tabandan ESKİ olup sonradan görünen alarm girmez', () => {
    const { st, fresh } = run(
      answer({ http: tab([item(9), item(8)], 3) }),           // 3 açık, yalnız en yeni 2 listeleniyor
      answer({ http: tab([item(8), item(2)], 2) }),           // 9 çözüldü, eski 2 görünür oldu
    )
    expect(fresh[1]).toEqual([])
    expect(st.entries).toEqual([])
  })
})

describe('tvAlarmModel — yalnız yeni kritik / yüksek', () => {
  it('uyarı düzeyi ve sahiplenilmiş yeni alarm girmez', () => {
    const { st } = run(
      answer({}),
      answer({ http: tab([item(1, { alert_level: 'WARNING' }), item(2, { acknowledged: true })]) }),
    )
    expect(st.entries).toEqual([])
  })

  it('tabandan sonra uyarı olarak açılıp yüksek düzeye çıkan alarm çıktığı an girer, taban öncesi alarm hiç girmez', () => {
    const { st, fresh } = run(
      answer({ http: tab([item(1, { alert_level: 'WARNING' })]) }),
      answer({ http: tab([item(4, { alert_level: 'WARNING' }), item(1, { alert_level: 'WARNING' })]) }),
      answer({ http: tab([item(4, { alert_level: 'HIGH' }), item(1, { alert_level: 'CRITICAL' })]) }),
    )
    expect(fresh[1]).toEqual([])
    expect(fresh[2]).toEqual([4])
    expect(st.entries.map((e) => e.id)).toEqual([4])
  })

  it('aynı alarm iki kez girmez (kapatılmış olsa da)', () => {
    let st = run(answer({}), answer({ http: tab([item(1)]) })).st
    st = dismissAlarm(st, 1)
    const r = stepAlarms(st, answer({ http: tab([item(1)]) }))
    expect(r.fresh).toEqual([])
    expect(r.state.entries).toEqual([])
  })

  it('birden çok yeni alarm en yeni üstte sıralanır; kayıt sınırı uygulanır', () => {
    const many = Array.from({ length: TV_ALARM_ENTRIES_MAX + 7 }, (_, i) => item(i + 1, { created_at: `2026-12-25T09:00:${String(i % 60).padStart(2, '0')}` }))
    const { st } = run(answer({}), answer({ http: tab(many) }))
    expect(st.entries.length).toBe(TV_ALARM_ENTRIES_MAX)
    const times = st.entries.map((e) => e.createdAt)
    expect([...times].sort().reverse()).toEqual(times)
  })
})

describe('tvAlarmModel — şeritten çıkma', () => {
  const opened = () => run(answer({}), answer({ http: tab([item(1), item(2)]) })).st

  it('sahiplenilen alarm çıkar', () => {
    const r = stepAlarms(opened(), answer({ http: tab([item(1, { acknowledged: true }), item(2)]) }))
    expect(r.state.entries.map((e) => e.id)).toEqual([2])
  })

  it('çözülen alarm (tür listesi tam ve alarm yok) çıkar; tür hiç yoksa da çıkar', () => {
    let r = stepAlarms(opened(), answer({ http: tab([item(2)]) }))
    expect(r.state.entries.map((e) => e.id)).toEqual([2])
    r = stepAlarms(r.state, answer({}))
    expect(r.state.entries).toEqual([])
  })

  it('liste kırpılmışsa ve alarm görünmüyorsa durum bilinmez — kalır', () => {
    const r = stepAlarms(opened(), answer({ http: tab([item(7, { alert_level: 'WARNING' })], 9) }))
    expect(r.state.entries.map((e) => e.id).sort()).toEqual([1, 2])
  })

  it('bilinmeyen yanıt (okunamadı) kayıtları silmez', () => {
    const st = opened()
    expect(stepAlarms(st, null).state.entries.length).toBe(2)
  })

  it('kullanıcı tek kaydı ya da hepsini kapatır', () => {
    expect(dismissAlarm(opened(), 1).entries.map((e) => e.id)).toEqual([2])
    expect(dismissAlarm(opened(), null).entries).toEqual([])
  })
})

describe('tvAlarmModel — gösterim', () => {
  it(`en çok ${TV_ALARM_MAX} kayıt + "+N"`, () => {
    const { st } = run(answer({}), answer({ http: tab([1, 2, 3, 4, 5].map((i) => item(i))) }))
    const v = visibleAlarms(st)
    expect(v.shown.length).toBe(TV_ALARM_MAX)
    expect(v.more).toBe(2)
    expect(visibleAlarms(emptyAlarmState())).toEqual({ shown: [], more: 0 })
  })

  it('kayıtta kişi adı yoktur (yalnız hedef, tür, düzey, saat)', () => {
    const { st } = run(answer({}), answer({ http: tab([item(1, { acknowledged_by: 'Ayşe Yılmaz', team_name: 'Takım' })]) }))
    expect(Object.keys(st.entries[0]).sort()).toEqual(['alertType', 'createdAt', 'domain', 'family', 'id', 'level'])
  })
})
