// Yıl Özeti (2026-12-31) — `/api/year-review/*` mock'ları. Veriler SAHTE (gerçek kişi / sicil / e-posta yok);
// takım adları gerçek uzunlukta AD adı biçiminde. Vitest (model / sayfa / dışa aktarım) ve e2e aynı fixture'ı kullanır.
export const YR_TEAM_LONG = 'Dijital Kanallar Uygulama Destek Takımı (7/24 Nöbet Grubu)'

const MONTHS = ['01', '02', '03', '04', '05', '06', '07', '08', '09', '10', '11', '12']

function monthly(fn) {
  return MONTHS.map((m, i) => ({ month: `2026-${m}`, ...fn(i) }))
}

function heatmap() {
  const rows = []
  for (let d = 0; d < 7; d++) {
    const row = []
    for (let h = 0; h < 24; h++) row.push(d < 5 && h >= 8 && h <= 18 ? 20 + ((d * 7 + h) % 30) : (h % 5 === 0 ? 1 : 0))
    rows.push(row)
  }
  return rows
}

/** Varsayılan metinler (sahte, kısa). */
export function yrTexts(over = {}) {
  return {
    lang: 'tr',
    intro: '2026 yılında Site Monitor ile birlikte izlemeyi, alarmları ve süreçleri tek yerde topladık.',
    thanks: 'Geri bildirim veren, sorun bildiren ve her gün kullanan tüm ekiplere teşekkür ederiz.',
    invite: '2027 için önerilerinizi "Sorun bildir" ile bize iletin; birlikte daha iyisini yapalım.',
    highlights: [
      { title: 'Kuantum Geçişi', body: 'Chrome kuralına hazırlık için yeni analiz sayfası.' },
      { title: 'Nöbet rutinleri', body: 'Takım kontrol listeleri, hatırlatmalar ve raporlar.' },
    ],
    version: 1,
    updated_at: null,
    updated_by_name: null,
    custom: false,
    ...over,
  }
}

/** Tam yıl yükü (2026, canlı yıl). `over.sections` bölüm bazında birleştirilir. */
export function yrData(over = {}) {
  const sections = {
    usage: {
      state: 'ok', users: 412, sessions: 18342, avg_sessions: 44.5,
      busiest_day: { day: '2026-10-14', weekday: 3, sessions: 211 }, audit_from: '2026-05-16',
      monthly: monthly((i) => (i < 4 ? { users: null, sessions: null, new_users: null } : { users: 120 + i * 20, sessions: 900 + i * 150, new_users: 10 + i })),
      new_users_total: 188,
      methods: { LOCAL: 1200, LDAP: 15000, REMEMBER_ME: 1800, OTP_PUSH: 300, OTP_EMAIL: 42 },
      methods_estimated: false,
      heatmap: heatmap(),
      top_users: [
        { user: 'ab•••c', team: YR_TEAM_LONG, sessions: 612 },
        { user: 'de•••f', team: 'Ödeme Sistemleri', sessions: 540 },
        { user: 'gh•••i', team: null, sessions: 301 },
      ],
      teams: [
        { team: YR_TEAM_LONG, members: 24, active: 22, pct: 91.7 },
        { team: 'Ödeme Sistemleri', members: 12, active: 9, pct: 75 },
      ],
      truncated: false,
    },
    screens: {
      state: 'ok', covered_from: '2026-10-02', covered_to: '2026-12-30', screens_used: 38, visits: 54210, hours: 1830.5, peak_people: 301,
      top: [
        { tab: 'dashboard', visits: 18000, hours: 610.2, people: 290 },
        { tab: 'alerthistory', visits: 9000, hours: 300.4, people: 150 },
        { tab: 'monitoring', visits: 7000, hours: 250, people: 140 },
      ],
      monthly: monthly((i) => ({ people: i >= 9 ? 200 + i * 10 : null })),
    },
    monitoring: {
      state: 'ok',
      types: [
        { type: 'http', total: 320, active: 300 }, { type: 'ping', total: 210, active: 205 },
        { type: 'port', total: 150, active: 140 }, { type: 'cert', total: 900, active: 880 },
        { type: 'heartbeat', total: 0, active: 0 },
      ],
      total: 1580, active: 1525, complete: true, checks: 98765432, availability_pct: 99.87, maintenance_excluded: true,
      checks_monthly: monthly((i) => ({ checks: i < 4 ? null : 8000000 + i * 100000 })),
      checks_by_type: [{ type: 'http', checks: 40000000, availability_pct: 99.9 }, { type: 'ping', checks: 30000000, availability_pct: 99.95 }],
    },
    alarms: {
      state: 'ok', opened: 5321, closed: 5280, by_level: { CRITICAL: 412, HIGH: 1200, WARNING: 3709 },
      top_types: [{ type: 'HTTP_DOWN', count: 1200 }, { type: 'PING_DOWN', count: 900 }, { type: 'SSL_EXPIRY', count: 300 }],
      monthly: monthly((i) => ({ opened: i < 4 ? null : 400 + (i % 3) * 50 })),
      mtta_minutes: 12, mtta_avg_minutes: 18, mtta_sample: 2100,
      mttr_minutes: 47, mttr_avg_minutes: 95, mttr_sample: 5100,
      covered_from: '2026-05-16', truncated: false,
    },
    notifications: {
      state: 'ok', email: 23400, email_from: '2026-06-01', push: 15200, push_from: '2026-06-01', noc: 840,
      storm_prevented: 1290, storm_from: '2026-09-30',
    },
    certificates: {
      state: 'ok', network: 860, uploaded: 40,
      renewals: { renewals: 210, before_expiry: 198, after_expiry: 12, lapses: 4, from: '2026-07-04', clamped: true, retention_days: 180 },
      tls_grades: { 'A+': 120, A: 500, B: 150, C: 40, F: 5 },
      quantum: { day: '2026-12-30', CRITICAL: 3, RISK: 120, PARTIAL: 40, READY: 600, UNKNOWN: 20, NOT_APPLICABLE: 40 },
    },
    processes: {
      state: 'ok', incidents: 86, postmortems: 21, actions: 140, actions_done: 112, actions_open: 28, weekly_reports: 420,
      channel_reports: 96, channel_report_channels: 12, routine_days: 1450, routine_teams: 9, reminders_done: 330, teams: 37,
    },
    thanks: {
      state: 'ok', feedback: 145, feedback_people: 88,
      feedback_categories: { BLOCKER: 30, ANNOYANCE: 40, SUGGESTION: 50, DOMAIN_TRANSFER: 5, OTHER: 15, LEGACY: 5 },
      feedback_teams: [YR_TEAM_LONG, 'Ödeme Sistemleri'], teams: [YR_TEAM_LONG, 'Ödeme Sistemleri', 'Ağ Operasyon'], team_count: 37,
    },
    product: {
      state: 'ok', releases: 214, feat: 120, fix: 88, perf: 6,
      first_version: '20.60.0', first_at: '2026-05-16', last_version: '20.282.0', last_at: '2026-12-30',
      monthly: monthly((i) => ({ releases: i < 4 ? null : 15 + (i % 4) * 3 })),
    },
  }
  const extra = over.sections || {}
  for (const [k, v] of Object.entries(extra)) sections[k] = v == null ? v : { ...(sections[k] || {}), ...v }
  const { sections: _ignored, ...rest } = over
  return {
    year: 2026, live: true, computed_at: '2026-12-31T09:10:00Z', source: 'live',
    period: { from: '2026-01-01', to: '2026-12-31', through: '2026-12-31' },
    sections,
    texts: yrTexts(),
    can_edit: true, can_recompute: true,
    ...rest,
  }
}

export function yrYears(over = {}) {
  return {
    years: [{ year: 2026, state: 'live', computed_at: '2026-12-31T09:10:00Z' }],
    current_year: 2026, first_year: 2026, can_edit: true,
    ...over,
  }
}

const json = (body, status = 200, headers = {}) => ({
  status, contentType: 'application/json', headers, body: JSON.stringify(body),
})

/**
 * `mockApi` (monitorMocks) SONRA çağrılır. `calls` verilirse istekler kaydedilir.
 * `data` / `years` / `texts` yük ya da `{ status, body }` hata cevabı olabilir.
 */
export async function mockYearReview(page, {
  data = yrData(), years = yrYears(), texts = yrTexts(), dataStatus = 200, yearsStatus = 200, calls = null,
  testMail = { result: 'sent', to: 'kisi@example.com' },
} = {}) {
  await page.route('**/api/year-review/**', async (route) => {
    const req = route.request()
    const url = new URL(req.url())
    const path = url.pathname.replace(/^.*\/api\/year-review/, '')
    calls?.push({ method: req.method(), path, search: url.search })
    if (path === '/years') {
      if (yearsStatus !== 200) return route.fulfill(json({ success: false, code: 'X', error: 'problem' }, yearsStatus))
      return route.fulfill(json({ success: true, data: years }))
    }
    let m = path.match(/^\/(\d{4})\/eml$/)
    if (m) {
      return route.fulfill({
        status: 200, contentType: 'message/rfc822',
        headers: { 'Content-Disposition': `attachment; filename="site-monitor-yil-ozeti-${m[1]}.eml"` },
        body: 'MIME-Version: 1.0\r\nSubject: Site Monitor 2026\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n<html><body>Site Monitor</body></html>\r\n',
      })
    }
    m = path.match(/^\/(\d{4})\/test-mail$/)
    if (m) return route.fulfill(json({ success: true, data: testMail }))
    m = path.match(/^\/(\d{4})\/texts$/)
    if (m) {
      if (req.method() === 'PUT') {
        const body = JSON.parse(req.postData() || '{}')
        return route.fulfill(json({ success: true, data: { ...texts, ...body, version: (texts.version || 0) + 1, custom: true } }))
      }
      return route.fulfill(json({ success: true, data: texts }))
    }
    m = path.match(/^\/(\d{4})\/recompute$/)
    if (m) return route.fulfill(json({ success: true, data }))
    m = path.match(/^\/(\d{4})$/)
    if (m) {
      if (dataStatus !== 200) return route.fulfill(json({ success: false, code: dataStatus === 404 ? 'NOT_FOUND' : 'X', error: 'problem' }, dataStatus))
      return route.fulfill(json({ success: true, data }))
    }
    return route.fulfill(json({ success: false, code: 'NOT_FOUND', error: 'not found' }, 404))
  })
}
