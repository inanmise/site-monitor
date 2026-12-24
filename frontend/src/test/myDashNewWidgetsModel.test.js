import { describe, expect, it } from 'vitest'
import {
  HB_PROBLEM_STATES, MAINT_HORIZON_MS, NOISY_MAX, NOISY_POLL_MS, RECENT_CHANGES_MAX, SLOW_POLL_MS, WEEKLY_TEAMS_MAX,
  durationParts, heartbeatLateSummary, heartbeatTone, istanbulDayKey, istanbulWeek,
  maintenanceUpcomingSummary, noisyMonitorTarget, noisySummary, noisyTarget, planDayText,
  recentChangesSummary, renewalPlansSummary, renewalTarget, sortWeeklyTeams, startsSoon, weeklyRank,
  weeklyStatusKey, weeklyStatusTone, weeklySummary, weeklyTone,
} from '../components/mydash/newWidgetsModel.js'

/** Kişisel Panom yeni veri kutularının saf modeli (P-B, 2026-12-24). Bilinmeyen asla yeşil değil. */

describe('nabız gecikenler', () => {
  const rows = [
    { id: 1, name: 'Gece yedeği', state: 'LATE', active: true, deadline_at: '2026-12-24T08:00:00Z' },
    { id: 2, name: 'Fatura aktarımı', state: 'FAILED', active: true, deadline_at: '2026-12-24T09:00:00Z' },
    { id: 3, name: 'Arşiv', state: 'UP', active: true },
    { id: 4, name: 'Rapor işi', state: 'OVERRUN', active: true },
    { id: 5, name: 'Eski iş', state: 'LATE', active: true, deadline_at: '2026-12-24T07:00:00Z' },
    { id: 6, name: 'Duraklatılmış', state: 'FAILED', active: false },
  ]

  it('etkin sorunlu izlemeler en kötüden, aynı durumda en eski son süre önce', () => {
    const s = heartbeatLateSummary({ rows, silent: false }, 10)
    expect(s.known).toBe(true)
    expect(s.rows.map((r) => r.id)).toEqual([2, 4, 5, 1])
    expect(s.problems).toBe(4)
    expect(s.failed).toBe(1)
    expect(s.active).toBe(5)
    expect(s.more).toBe(0)
    expect(heartbeatTone(s)).toBe('danger')
  })

  it('üst sınır ve "N daha"', () => {
    const s = heartbeatLateSummary({ rows }, 2)
    expect(s.rows).toHaveLength(2)
    expect(s.more).toBe(2)
  })

  it('yalnız gecikme turuncu; sorun yoksa YALNIZ her durum biliniyorsa yeşil', () => {
    expect(heartbeatTone(heartbeatLateSummary({ rows: [{ id: 1, state: 'LATE', active: true }], silent: false }))).toBe('warning')
    expect(heartbeatTone(heartbeatLateSummary({ rows: [{ id: 1, state: 'UP', active: true }], silent: false }))).toBe('success')
    // bilinmeyen durum → gri
    const unknown = heartbeatLateSummary({ rows: [{ id: 1, state: 'UP', active: true }, { id: 2, state: 'YENI', active: true }] })
    expect(unknown.unknownStates).toBe(1)
    expect(heartbeatTone(unknown)).toBe('muted')
    // alım sessiz → gri
    expect(heartbeatTone(heartbeatLateSummary({ rows: [{ id: 1, state: 'UP', active: true }], silent: true }))).toBe('muted')
    // hiç etkin izleme yok → gri (yeşil değil)
    expect(heartbeatTone(heartbeatLateSummary({ rows: [] }))).toBe('muted')
  })

  it('alım sessizliği bilinmiyorsa (eski sürüm: alan yok) yeşil değil — P-B incelemesi', () => {
    const rowsUp = [{ id: 1, state: 'UP', active: true }]
    for (const silent of [undefined, null, 'false', 0]) {
      const s = heartbeatLateSummary({ rows: rowsUp, silent })
      expect(s.silent).toBeNull()
      expect(heartbeatTone(s)).toBe('muted')
    }
    expect(heartbeatLateSummary({ rows: rowsUp, silent: false }).silent).toBe(false)
    expect(heartbeatLateSummary({ rows: rowsUp, silent: true }).silent).toBe(true)
  })

  it('etkin anahtarsız (NO_KEY) izleme turuncu ve ayrı sayılır, asla "hepsi zamanında" yeşili değil', () => {
    const s = heartbeatLateSummary({ rows: [
      { id: 1, state: 'UP', active: true }, { id: 2, state: 'NO_KEY', active: true },
      { id: 3, state: 'NO_KEY', active: false },
    ], silent: false })
    expect(s.noKey).toBe(1)
    expect(s.problems).toBe(0)
    expect(s.unknownStates).toBe(0)
    expect(heartbeatTone(s)).toBe('warning')
    // yalnız duraklatılmış anahtarsız → sayılmaz, diğerleri bilinen ve sağlıklı → yeşil
    const paused = heartbeatLateSummary({ rows: [{ id: 1, state: 'UP', active: true }, { id: 3, state: 'NO_KEY', active: false }], silent: false })
    expect(paused.noKey).toBe(0)
    expect(heartbeatTone(paused)).toBe('success')
    // başarısız varken yine kırmızı
    expect(heartbeatTone(heartbeatLateSummary({ rows: [{ id: 1, state: 'FAILED', active: true }, { id: 2, state: 'NO_KEY', active: true }] }))).toBe('danger')
  })

  it('okunamayan veri bilinmiyor', () => {
    for (const d of [null, undefined, {}, { rows: 'x' }]) {
      const s = heartbeatLateSummary(d)
      expect(s.known).toBe(false)
      expect(heartbeatTone(s)).toBe('muted')
    }
  })

  it('sorun durumları sunucu sırasındaki en kötü üç durum', () => {
    expect(HB_PROBLEM_STATES).toEqual(['FAILED', 'OVERRUN', 'LATE'])
  })
})

describe('haftalık rapor', () => {
  // Yalnız /this-week yanıtı (P-B incelemesi 2026-12-25): geçen hafta ve "kim" sunucudan gelir, rapor listesi okunmaz.
  const base = {
    year: 2026, week: 52, prev_year: 2026, prev_week: 51, due_at: '2026-12-25T15:00:00Z', is_past: false,
    teams: [
      { team_id: 1, team_name: 'Beta', status: 'APPROVED', report_id: 10, sent_at: '2026-12-23T10:00:00', who: 'PO Kişi',
        prev: { status: 'APPROVED', report_id: 9, sent_at: '2026-12-16T10:00:00', who: 'PO Kişi' } },
      { team_id: 2, team_name: 'Alfa', status: 'MISSING', report_id: null, who: null,
        prev: { status: 'APPROVED', report_id: 21, sent_at: null, who: 'Ayşe Yılmaz' } },
      { team_id: 3, team_name: 'Gama', status: 'DRAFT', report_id: 30, who: '  ' },
      { team_id: 4, team_name: 'Delta', status: 'PENDING_APPROVAL', report_id: 40, who: 'Ali Kaya',
        prev: { status: 'MISSING', report_id: null, sent_at: null, who: null } },
    ],
  }

  it('en kötü önce, en çok üç takım, geçen hafta sunucunun prev alanından', () => {
    const s = weeklySummary(base)
    expect(s.known).toBe(true)
    expect(s.lastSupported).toBe(true)
    expect(s.rows.map((r) => r.team_name)).toEqual(['Alfa', 'Gama', 'Delta'])
    expect(s.rows).toHaveLength(WEEKLY_TEAMS_MAX)
    expect(s.more).toBe(1)
    expect(s.total).toBe(4)
    expect(s.missing).toBe(1)
    expect(s.approved).toBe(1)
    expect(s.attention).toBe(0)
    expect(s.dueAt).toBe('2026-12-25T15:00:00Z')

    const [alfa, gama, delta] = s.rows
    expect(alfa.now).toMatchObject({ status: 'MISSING', who: null, reportId: null })
    expect(alfa.last).toMatchObject({ status: 'APPROVED', who: 'Ayşe Yılmaz', reportId: 21, unknown: false, oldServer: false })
    // takımın prev alanı yok → "okunamadı", eksik sayılmaz
    expect(gama.last).toMatchObject({ status: null, unknown: true, oldServer: false })
    expect(gama.now).toMatchObject({ reportId: 30, who: null })
    expect(delta.last).toMatchObject({ status: 'MISSING', who: null, unknown: false })
    expect(delta.now.who).toBe('Ali Kaya')
    expect(weeklyTone(s)).toBe('warning')
  })

  it('eski sürüm (prev_year / prev_week yok): geçen hafta "bu sürümde yok", ton yalnız bu haftadan', () => {
    const old = { ...base, prev_year: undefined, prev_week: undefined }
    const s = weeklySummary(old)
    expect(s.lastSupported).toBe(false)
    expect(s.rows.every((r) => r.last.unknown && r.last.oldServer && r.last.status === null)).toBe(true)
    expect(weeklyTone(s)).toBe('warning')
    // eski sürümde takımın prev'i gelse bile kullanılmaz (alan yalnız hafta numarasıyla anlamlı)
    const allApproved = weeklySummary({ year: 2026, week: 52, teams: [{ team_id: 1, team_name: 'A', status: 'APPROVED', prev: { status: 'MISSING' } }] })
    expect(allApproved.rows[0].last.oldServer).toBe(true)
    expect(weeklyTone(allApproved)).toBe('success')
  })

  it('son giriş geçtiyse eksik / taslak dikkat ister', () => {
    const s = weeklySummary({ ...base, is_past: true })
    expect(s.attention).toBe(2)
    expect(weeklyTone(s)).toBe('danger')
  })

  it('iade edilen rapor dikkat ister', () => {
    const s = weeklySummary({ ...base, teams: [{ team_id: 9, team_name: 'X', status: 'REJECTED' }] })
    expect(s.attention).toBe(1)
    expect(weeklyTone(s)).toBe('danger')
  })

  it('yeşil yalnız TÜM takımlar onaylıysa (görünmeyenler dahil)', () => {
    const all = Array.from({ length: 5 }, (_, i) => ({ team_id: i + 1, team_name: 'T' + i, status: 'APPROVED' }))
    const s = weeklySummary({ ...base, teams: all })
    expect(s.more).toBe(2)
    expect(weeklyTone(s)).toBe('success')
    const mixed = weeklySummary({ ...base, teams: [...all, { team_id: 9, team_name: 'Z', status: 'PENDING_APPROVAL' }] })
    expect(weeklyTone(mixed)).toBe('muted')
  })

  it('bilinmeyen yeni durum yeşil değil', () => {
    const s = weeklySummary({ ...base, teams: [{ team_id: 1, team_name: 'A', status: 'ARCHIVED' }] })
    expect(weeklyTone(s)).toBe('muted')
    expect(weeklyStatusKey('ARCHIVED')).toBeNull()
  })

  it('okunamayan / takımsız yanıt', () => {
    expect(weeklySummary(null).known).toBe(false)
    expect(weeklyTone(weeklySummary(null))).toBe('muted')
    const none = weeklySummary({ ...base, teams: [] })
    expect(none.known).toBe(true)
    expect(none.total).toBe(0)
    expect(weeklyTone(none)).toBe('muted')
  })

  it('durum anahtarları, tonlar ve sıra', () => {
    expect(weeklyStatusKey('MISSING')).toBe('wr.tw.stMissing')
    expect(weeklyStatusKey('DRAFT')).toBe('wr.statusDraft')
    expect(weeklyStatusKey('PENDING_APPROVAL')).toBe('wr.statusPending')
    expect(weeklyStatusKey('REJECTED')).toBe('wr.statusRejected')
    expect(weeklyStatusKey('APPROVED')).toBe('wr.statusApproved')
    expect(weeklyStatusKey('APPROVED', '2026-12-01')).toBe('wr.statusSent')
    expect(weeklyStatusTone('APPROVED')).toBe('success')
    expect(weeklyStatusTone('PENDING_APPROVAL')).toBe('info')
    expect(weeklyStatusTone('REJECTED')).toBe('danger')
    expect(weeklyStatusTone('MISSING', false)).toBe('warning')
    expect(weeklyStatusTone('DRAFT', true)).toBe('danger')
    expect(weeklyStatusTone(null)).toBe('muted')
    expect(weeklyRank('MISSING')).toBeLessThan(weeklyRank('APPROVED'))
    expect(weeklyRank('YENI')).toBe(-1)
    expect(sortWeeklyTeams(null)).toEqual([])
  })
})

describe('bu haftanın yenileme planları', () => {
  // 2026-12-24 Perşembe 12:00 İstanbul
  const now = Date.UTC(2026, 11, 24, 9, 0)

  it('İstanbul haftası ve gün anahtarı', () => {
    expect(istanbulWeek(now)).toEqual({ today: '2026-12-24', monday: '2026-12-21', sunday: '2026-12-27' })
    // UTC pazar 21:30 = İstanbul pazartesi 00:30 → yeni hafta
    expect(istanbulWeek(Date.UTC(2026, 11, 27, 21, 30))).toEqual({ today: '2026-12-28', monday: '2026-12-28', sunday: '2027-01-03' })
    expect(istanbulDayKey(Date.UTC(2026, 11, 31, 22, 0))).toBe('2027-01-01')
  })

  it('bu haftanın planları, yenilenmiş sertifika hariç, güne göre', () => {
    const data = {
      certs: [
        { domain: 'odeme.example.com', team_name: 'Ödeme', renewal_planned_at: '2026-12-26', renewal_planned_by: 'Ayşe', renewal_plan_state: 'planned' },
        { domain: 'eski.example.com', renewal_planned_at: '2026-12-22', renewal_plan_state: 'planned' },
        { domain: 'yenilendi.example.com', renewal_planned_at: '2026-12-23', renewal_plan_state: 'done' },
        { domain: 'gelecek.example.com', renewal_planned_at: '2026-12-29', renewal_plan_state: 'planned' },
        { domain: 'bugun.example.com', renewal_planned_at: '2026-12-24T10:00:00', renewal_plan_state: 'planned' },
        { domain: 'tarihsiz.example.com', renewal_planned_at: null },
      ],
      domains: [
        { id: 7, name: 'Kurumsal alan', domain: 'example.com.tr', renewal_planned_at: '2026-12-27', team_name: 'Web' },
        { id: 8, name: 'x', domain: 'x', renewal_planned_at: 'bozuk' },
      ],
    }
    const s = renewalPlansSummary(data, now, 10)
    expect(s.known).toBe(true)
    expect(s.rows.map((r) => r.name)).toEqual(['eski.example.com', 'bugun.example.com', 'odeme.example.com', 'Kurumsal alan'])
    expect(s.total).toBe(4)
    expect(s.past).toBe(1)
    expect(s.rows[0].past).toBe(true)
    expect(s.rows[1].today).toBe(true)
    expect(s.rows[2]).toMatchObject({ kind: 'cert', team: 'Ödeme', by: 'Ayşe', day: '2026-12-26' })
    expect(s.rows[3]).toMatchObject({ kind: 'domain', sub: 'example.com.tr', id: 7 })
    const capped = renewalPlansSummary(data, now, 2)
    expect(capped.rows).toHaveLength(2)
    expect(capped.more).toBe(2)
  })

  it('alan adı bölümü okunamadıysa (domains_error) o kısım "okunamadı", asla "plan yok" — P-B incelemesi', () => {
    const data = { certs: [{ domain: 'odeme.example.com', renewal_planned_at: '2026-12-26', renewal_plan_state: 'planned' }],
      domains: [], domains_error: true }
    const s = renewalPlansSummary(data, now)
    expect(s.known).toBe(true)
    expect(s.domainsUnreadable).toBe(true)
    expect(s.total).toBe(1)
    const none = renewalPlansSummary({ certs: [], domains: [], domains_error: true }, now)
    expect(none.known).toBe(true)
    expect(none.total).toBe(0)
    expect(none.domainsUnreadable).toBe(true)
    // sertifikalar da yoksa tamamen bilinmiyor
    expect(renewalPlansSummary({ domains: [], domains_error: true }, now).known).toBe(false)
    expect(renewalPlansSummary({ certs: [], domains: [] }, now).domainsUnreadable).toBe(false)
  })

  it('iki liste de yoksa bilinmiyor; biri varsa okunur', () => {
    expect(renewalPlansSummary(null, now).known).toBe(false)
    expect(renewalPlansSummary({}, now).known).toBe(false)
    const onlyCerts = renewalPlansSummary({ certs: [] }, now)
    expect(onlyCerts.known).toBe(true)
    expect(onlyCerts.total).toBe(0)
  })

  it('hedefler', () => {
    expect(renewalTarget({ kind: 'cert', domain: 'a.example.com' })).toEqual({ tab: 'dashboard', params: { domain: 'a.example.com', open: 'cert' } })
    expect(renewalTarget({ kind: 'domain', id: 7 })).toEqual({ tab: 'domain', params: { monitor: '7' } })
    expect(renewalTarget({ kind: 'domain', id: null })).toBeNull()
  })

  it('gün metni', () => {
    expect(planDayText(null, 'tr')).toBe('—')
    expect(planDayText('2026-12-26', 'en')).toMatch(/26/)
    expect(planDayText('2026-12-26', 'tr')).toMatch(/26/)
  })
})

describe('son değişiklikler', () => {
  const changes = [
    { kind: 'HTTP', resource_id: 12, seq: 3, resource_name: 'Ödeme sayfası', event_type: 'UPDATE', actor_name: 'Ayşe', team_name: 'Ödeme', at: '2026-12-24T08:00:00', changes: '{"active":{"from":true,"to":false}}' },
    { kind: 'ping', resource_id: 5, seq: 1, resource_name: null, event_type: 'DELETE', resource_deleted: true },
    { kind: 'yeni_tur', resource_id: 9, seq: 2, resource_name: 'Bilinmeyen', event_type: 'CREATE' },
  ]

  it('satırlar, olay, silinmiş ve hedef', () => {
    const s = recentChangesSummary({ changes })
    expect(s.known).toBe(true)
    expect(s.rows[0]).toMatchObject({ name: 'Ödeme sayfası', kind: 'http', event: 'PAUSE', actor: 'Ayşe', team: 'Ödeme', deleted: false })
    expect(s.rows[0].target).toEqual({ tab: 'http', params: { monitor: 12, mtab: 'changes' } })
    expect(s.rows[1]).toMatchObject({ name: '#5', deleted: true, event: 'DELETE' })
    // silinmiş izleme → konsoldaki satır
    expect(s.rows[1].target).toEqual({ tab: 'monitorchanges', params: { ch_id: 'ping:5:1' } })
    // sayfası olmayan tür → konsoldaki satır
    expect(s.rows[2].target).toEqual({ tab: 'monitorchanges', params: { ch_id: 'yeni_tur:9:2' } })
  })

  it('en çok 10 satır; okunamayan bilinmiyor', () => {
    const many = Array.from({ length: 15 }, (_, i) => ({ kind: 'http', resource_id: i, seq: i }))
    expect(recentChangesSummary({ changes: many }).rows).toHaveLength(RECENT_CHANGES_MAX)
    expect(recentChangesSummary({ changes: many }, 3).rows).toHaveLength(3)
    expect(recentChangesSummary(null).known).toBe(false)
    expect(recentChangesSummary({ changes: 'x' }).known).toBe(false)
  })
})

describe('en gürültülü izlemeler', () => {
  it('gürültü analizi en sık 15 dakikada bir okunur (diğer yavaş kutular 5 dk)', () => {
    expect(NOISY_POLL_MS).toBeGreaterThanOrEqual(15 * 60_000)
    expect(SLOW_POLL_MS).toBe(5 * 60_000)
  })

  const top = [
    { domain: 'odeme.example.com', type: 'HTTP_DOWN', count: 42, monitor_type: 'http', team_name: 'Ödeme' },
    { domain: '  ', type: 'PING_DOWN', count: 3 },
    { domain: 'cert.example.com', type: 'EXPIRY', count: '7', monitor_type: 'cert' },
    { domain: 'erisim.example.com', type: 'ACCESSIBILITY', count: 'bozuk' },
    { domain: 'a', type: 'X', count: 1 }, { domain: 'b', type: 'X', count: 1 }, { domain: 'c', type: 'X', count: 1 },
  ]

  it('en çok beş, boş hedef atlanır, sayı bilinmezse null', () => {
    const s = noisySummary({ top })
    expect(s.known).toBe(true)
    expect(s.rows).toHaveLength(NOISY_MAX)
    expect(s.rows[0]).toMatchObject({ domain: 'odeme.example.com', count: 42, monitorType: 'http', team: 'Ödeme' })
    expect(s.rows[1].count).toBe(7)
    expect(s.rows[2].count).toBeNull()
    expect(s.total).toBe(top.length)
    expect(noisySummary(null).known).toBe(false)
  })

  it('hedefler', () => {
    expect(noisyTarget({ domain: 'a.example.com' })).toEqual({ tab: 'alerthistory', params: { q: 'a.example.com' } })
    expect(noisyTarget({ domain: '' })).toBeNull()
    expect(noisyMonitorTarget({ domain: 'a', monitorType: 'http' })).toEqual({ tab: 'http', params: { q: 'a' } })
    expect(noisyMonitorTarget({ domain: 'a', monitorType: 'cert' })).toEqual({ tab: 'dashboard', params: { domain: 'a', open: 'cert' } })
    expect(noisyMonitorTarget({ domain: 'a', type: 'ACCESSIBILITY' })).toEqual({ tab: 'uptime', params: { q: 'a' } })
  })
})

describe('yaklaşan bakım pencereleri', () => {
  const now = Date.UTC(2026, 11, 24, 9, 0)
  const iso = (ms) => new Date(ms).toISOString()
  const H = 3_600_000

  it('7 gün içinde başlayacaklar, en yakın önce; duraklatılmış / bitmiş / sürmekte olan hariç', () => {
    const list = [
      { id: 1, name: 'Veritabanı yükseltme', next_occurrence: iso(now + 30 * H), duration_minutes: 90, target_count: 4 },
      { id: 2, name: 'Ağ bakımı', next_occurrence: iso(now + 2 * H), duration_minutes: 45, all_monitors: true },
      { id: 3, name: 'Duraklatılmış', next_occurrence: iso(now + 3 * H), status: 'paused' },
      { id: 4, name: 'Bitti', next_occurrence: iso(now + 3 * H), status: 'completed' },
      { id: 5, name: 'Çok uzak', next_occurrence: iso(now + MAINT_HORIZON_MS + H) },
      { id: 6, name: 'Geçmiş', next_occurrence: iso(now - H) },
      { id: 7, name: '', next_occurrence: iso(now + 5 * H), active: true },
      { id: 8, name: 'Pasif', next_occurrence: iso(now + 5 * H), active: false },
      { id: 9, name: 'Tarihsiz', next_occurrence: null },
      // bölgesiz damga UTC sayılır
      { id: 10, name: 'Bölgesiz', next_occurrence: '2026-12-25T09:00:00' },
    ]
    const s = maintenanceUpcomingSummary(list, now, 10)
    expect(s.known).toBe(true)
    expect(s.rows.map((r) => r.id)).toEqual([2, 7, 10, 1])
    expect(s.rows[0]).toMatchObject({ allMonitors: true, durationMinutes: 45 })
    expect(s.rows[1].name).toBe('#7')
    expect(s.rows[3]).toMatchObject({ targetCount: 4, allMonitors: false })
    const capped = maintenanceUpcomingSummary(list, now, 2)
    expect(capped.more).toBe(2)
    expect(maintenanceUpcomingSummary(null, now).known).toBe(false)
    expect(maintenanceUpcomingSummary({ data: [] }, now).known).toBe(false)
  })

  it('süre parçaları ve "yakında"', () => {
    expect(durationParts(45)).toEqual({ days: 0, hours: 0, mins: 45 })
    expect(durationParts(150)).toEqual({ days: 0, hours: 2, mins: 30 })
    expect(durationParts(1560)).toEqual({ days: 1, hours: 2, mins: 0 })
    expect(durationParts(0)).toBeNull()
    expect(durationParts(null)).toBeNull()
    expect(startsSoon(now + 23 * H, now)).toBe(true)
    expect(startsSoon(now + 25 * H, now)).toBe(false)
  })
})
