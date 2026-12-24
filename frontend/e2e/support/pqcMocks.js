// Kuantum Geçişi analiz sayfası (paket D, 2026-12-11) — `/api/pqc/overview` mock'u. Gerçek uzunlukta AD takım adı ve
// uzun CA adı; `mockApi` (monitorMocks) SONRA çağrılır (Playwright son kaydedilen yolu önce dener).
export const PQC_TEAM_LONG = 'Dijital Kanallar Uygulama Destek Takımı (7/24 Nöbet Grubu)'
export const PQC_LONG_DOMAIN = 'kurumsal-musteri-portali-ve-odeme-yonlendirme-servisi.example.com'

const lv = (o) => ({ CRITICAL: 0, RISK: 0, PARTIAL: 0, READY: 0, UNKNOWN: 0, NOT_APPLICABLE: 0, ...o })

export function pqcOverview(over = {}) {
  return {
    deadline: '2027-03-15', days_left: 94, generated_at: '2026-12-11T10:00:00Z',
    total: 42, network_total: 40,
    levels: lv({ CRITICAL: 3, RISK: 12, PARTIAL: 4, READY: 18, UNKNOWN: 3, NOT_APPLICABLE: 2 }),
    reasons: { CHROME_P256_CA: 3, NO_TLS13: 5, NO_PQ_KEX: 12, LEAF_P256: 7, KEX_UNMEASURED: 3, CHAIN_UNKNOWN: 1, PRIVATE_PKI: 6 },
    tls13: { yes: 32, no: 5, unknown: 3 },
    kex_groups: [{ group: 'X25519MLKEM768', count: 22 }, { group: 'x25519', count: 10 }, { group: 'secp256r1', count: 5 }],
    kex_unknown: 3,
    chain: { affected: 3, private: 6, ok: 31, unknown: 2 },
    by_ca: [{ name: 'CN=Kurumsal Örnek Güvenli Sunucu Sertifika Otoritesi ECC 2023 – Uzun Ad, O=Örnek A.Ş., C=TR', count: 2 },
      { name: 'CN=Sectigo ECC Domain Validation Secure Server CA', count: 1 }],
    by_ca_total: 2,
    by_team: [
      { team_id: 41, team_name: PQC_TEAM_LONG, total: 20, levels: lv({ CRITICAL: 2, RISK: 6, PARTIAL: 2, READY: 9, UNKNOWN: 1 }) },
      { team_id: 7, team_name: 'Ödeme Sistemleri', total: 15, levels: lv({ CRITICAL: 1, RISK: 5, PARTIAL: 2, READY: 6, UNKNOWN: 1 }) },
      { team_id: null, team_name: null, total: 7, levels: lv({ RISK: 1, READY: 3, UNKNOWN: 1, NOT_APPLICABLE: 2 }) },
    ],
    by_tier: [
      { tier: 1, total: 12, levels: lv({ CRITICAL: 2, RISK: 3, READY: 7 }) },
      { tier: 2, total: 20, levels: lv({ CRITICAL: 1, RISK: 7, PARTIAL: 4, READY: 8 }) },
      { tier: null, total: 10, levels: lv({ RISK: 2, READY: 3, UNKNOWN: 3, NOT_APPLICABLE: 2 }) },
    ],
    top: [
      { domain: PQC_LONG_DOMAIN, port: 443, level: 'CRITICAL', reasons: ['CHROME_P256_CA', 'LEAF_P256'], team_id: 41,
        team_name: PQC_TEAM_LONG, tier: 1, issuer_cn: 'Kurumsal Örnek ECC CA', chrome_p256_ca_link: 'INTERMEDIATE',
        tls13_supported: true, pq_kex_group: 'X25519MLKEM768', days_remaining: 120, not_after: '2027-04-10T08:00:00Z' },
      { domain: 'odeme.example.com', port: 8443, level: 'RISK', reasons: ['NO_TLS13', 'NO_PQ_KEX'], team_id: 7,
        team_name: 'Ödeme Sistemleri', tier: 2, issuer_cn: 'R11', chrome_p256_ca_link: null,
        tls13_supported: false, pq_kex_group: null, days_remaining: 40, not_after: '2027-01-20T08:00:00Z' },
    ],
    top_total: 19, top_truncated: true,
    critical_expiry: { before_deadline: 2, after_deadline: 1, unknown: 0, expired: 0, months_truncated: false,
      months: [{ month: '2027-01', count: 1 }, { month: '2027-02', count: 1 }, { month: '2027-04', count: 1 }] },
    scope: 'mine', visible_to_all: true,
    ...over,
  }
}

/** `/api/pqc/series` yanıtı: `days` günlük nokta (kritik + riskli azalan, hazır bugünkü canlı 18'e doğru artan), son gün 2026-12-11. */
export function pqcSeries(days = 30, over = {}) {
  const points = []
  const end = Date.UTC(2026, 11, 11)
  for (let i = days - 1; i >= 0; i--) {
    const d = new Date(end - i * 86400000).toISOString().slice(0, 10)
    const k = days - 1 - i
    points.push({ day: d, ...lv({ CRITICAL: Math.max(3, 9 - Math.floor(k / 5)), RISK: Math.max(12, 20 - Math.floor(k / 4)),
      PARTIAL: 4, READY: Math.max(2, 18 - Math.floor(i / 3)), UNKNOWN: 3, NOT_APPLICABLE: 2 }) })
  }
  return { points, collecting_since: points[0]?.day ?? null, deadline: '2027-03-15', days, today: '2026-12-11', scope: 'mine', ...over }
}

export async function mockPqc(page, { data = pqcOverview(), status = 200, calls = null, series = pqcSeries(90), seriesStatus = 200 } = {}) {
  // Seviye değişiklikleri kartı (2026-12-24): varsayılan boş liste — kendi spesifikasyonu (pqc-level-changes) sonradan
  // daha özel rota kaydeder
  await page.route((u) => new URL(u).pathname === '/api/pqc/level-changes', (route) => route.fulfill({
    status: 200, contentType: 'application/json',
    body: JSON.stringify({ success: true, data: { rows: [], page: 0, size: 25, total: 0, total_capped: false, truncated: false, has_more: false } }),
  }))
  await page.route((u) => new URL(u).pathname === '/api/pqc/series', (route) => {
    if (seriesStatus !== 200) {
      return route.fulfill({ status: seriesStatus, contentType: 'application/json',
        body: JSON.stringify({ success: false, code: seriesStatus === 404 ? 'NOT_FOUND' : 'INTERNAL_ERROR', error: 'x' }) })
    }
    const days = Number(new URL(route.request().url()).searchParams.get('days')) || 90
    return route.fulfill({ status: 200, contentType: 'application/json',
      body: JSON.stringify({ success: true, data: series && series.points.length > 2 ? pqcSeries(days) : series }) })
  })
  await page.route((u) => new URL(u).pathname === '/api/pqc/overview', (route) => {
    if (calls) calls.push(Object.fromEntries(new URL(route.request().url()).searchParams))
    if (status !== 200) {
      return route.fulfill({ status, contentType: 'application/json',
        body: JSON.stringify({ success: false, code: status === 403 ? 'FORBIDDEN' : 'INTERNAL_ERROR', error: 'x' }) })
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data }) })
  })
}

// ── Kuantum geçişi paket F2 (2026-12-12): yenileme planı, takım hazırlık puanı, "ne olursa" simülasyonu ──
export const PQC_PLAN_NOTE_LONG = 'CA değişimi için değişiklik kurulu onayı bekleniyor; yeni ara sertifika zinciri UG ekibince test ortamında doğrulanacak'

/** F2 özet yanıtı: planlar okundu, kritik plan sayıları, takım / kurum puanı, hedef. */
export function pqcOverviewF2(over = {}) {
  const base = pqcOverview()
  return {
    ...base,
    renewal_plans: 'ok',
    critical_plans: { planned: 2, after_deadline: 1, unplanned: 1 },
    score: { score: 58, decided: 37, unknown: 3 },
    team_target: 90, team_target_date: '2027-03-15',
    by_team: base.by_team.map((r, i) => ({ ...r, score: [52, 61, 95][i], score_decided: [19, 14, 4][i], score_unknown: [1, 1, 0][i] })),
    top: [
      { ...base.top[0], renewal_planned_at: '2027-04-01', renewal_planned_note: PQC_PLAN_NOTE_LONG, plan_after_deadline: true },
      { ...base.top[1], plan_after_deadline: false },
    ],
    ...over,
  }
}

/** Takım eğilimi (`/api/pqc/series?team=`): her noktada puan; ilk gün puansız (boşluk). */
export function pqcTeamSeries(days = 30, team = '41', over = {}) {
  const s = pqcSeries(days)
  return {
    ...s,
    points: s.points.map((p, i) => ({ ...p, score: i === 0 ? null : Math.min(100, 40 + Math.floor(i / 2)) })),
    team, team_target: 90, ...over,
  }
}

/** `/api/pqc/simulate` yanıtı. */
export function pqcSimResult(over = {}) {
  return {
    simulation: true, target: 'chain', selector: { kind: 'ca', ca: 'x' },
    matched: 2, changed: 2, unsimulated: 0,
    before: lv({ CRITICAL: 2 }), after: lv({ RISK: 1, PARTIAL: 1 }),
    scope_before: lv({ CRITICAL: 3, RISK: 12, PARTIAL: 4, READY: 18, UNKNOWN: 3, NOT_APPLICABLE: 2 }),
    scope_after: lv({ CRITICAL: 1, RISK: 13, PARTIAL: 5, READY: 18, UNKNOWN: 3, NOT_APPLICABLE: 2 }),
    score_before: { score: 58, decided: 37, unknown: 3 }, score_after: { score: 63, decided: 37, unknown: 3 },
    critical_expiry: { before_deadline: 1, after_deadline: 1, unknown: 0 },
    deadline: '2027-03-15', days_left: 94, scope: 'mine',
    ...over,
  }
}

/** F2 yollarını kaydeder (mockPqc'den SONRA çağrılır): simülasyon, takım serisi, yenileme planı. */
export async function mockPqcF2(page, { sim = pqcSimResult(), simStatus = 200, simCalls = null, planCalls = null } = {}) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/simulate', (route) => {
    if (simCalls) simCalls.push(Object.fromEntries(new URL(route.request().url()).searchParams))
    if (simStatus !== 200) {
      return route.fulfill({ status: simStatus, contentType: 'application/json',
        body: JSON.stringify({ success: false, code: simStatus === 404 ? 'NOT_FOUND' : 'VALIDATION_FAILED', error: 'x' }) })
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: sim }) })
  })
  await page.route((u) => new URL(u).pathname === '/api/pqc/series', (route) => {
    const q = new URL(route.request().url()).searchParams
    const days = Number(q.get('days')) || 90
    const data = q.get('team') ? pqcTeamSeries(days, q.get('team')) : pqcSeries(days)
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data }) })
  })
  await page.route((u) => /^\/api\/forecast\/[^/]+\/plan$/.test(new URL(u).pathname), (route) => {
    const domain = decodeURIComponent(new URL(route.request().url()).pathname.split('/')[3])
    const body = route.request().postData() ? JSON.parse(route.request().postData()) : {}
    if (planCalls) planCalls.push({ method: route.request().method(), domain, ...body })
    const data = route.request().method() === 'DELETE'
      ? { domain, renewal_planned_at: null, renewal_planned_note: null, changed: true }
      : { domain, renewal_planned_at: body.date, renewal_planned_note: body.note || null }
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data }) })
  })
}

// ── Kuantum geçişi paket H (2026-12-24): grafikler — neden etkisi, öncelik haritası, takım puanı eğilimi ──
/** H özet yanıtı: F2 (takım puanları) + `reason_impact` + `top_by_priority` (gerçek uzunlukta alan adı, bitişi bilinmeyen bir satır). */
export function pqcOverviewH(over = {}) {
  const base = pqcOverviewF2()
  const prio = (r, priority, band, hndl, sens) => ({ ...r, priority, priority_band: band, hndl, data_sensitivity: sens })
  return {
    ...base,
    reason_impact: { considered: 19, unsimulated: 1, items: [
      { reason: 'NO_PQ_KEX', affected: 12, improved: 8, resolved: 4, from_critical: 0 },
      { reason: 'CHROME_P256_CA', affected: 3, improved: 3, resolved: 1, from_critical: 3 },
      { reason: 'NO_TLS13', affected: 5, improved: 2, resolved: 0, from_critical: 0 },
      { reason: 'LEAF_P256', affected: 7, improved: 0, resolved: 0, from_critical: 0 },
    ] },
    top_by_priority: [
      prio(base.top[0], 92, 'P1', true, 'SECRET'),
      prio(base.top[1], 61, 'P2', false, 'INTERNAL'),
      prio({ ...base.top[1], domain: 'hesap-ozeti.example.com', port: 443, days_remaining: 210, tier: 3 }, 44, 'P3', false, null),
      prio({ ...base.top[1], domain: 'kart-limit.example.com', port: 443, days_remaining: 75, tier: 1 }, 78, 'P1', true, 'CONFIDENTIAL'),
      prio({ ...base.top[1], domain: 'eski-api.example.com', port: 443, days_remaining: null, tier: null }, 55, 'P2', false, null),
    ],
    ...over,
  }
}

/** `/api/pqc/team-scores` yanıtı: üç takım (biri takımsız), son gün 2026-12-11; 2. günde birinci takım puansız (boşluk). */
export function pqcTeamScores(days = 30, over = {}) {
  const end = Date.UTC(2026, 11, 11)
  const pts = (base, gapAt = -1) => Array.from({ length: days }, (_, i) => {
    const day = new Date(end - (days - 1 - i) * 86400000).toISOString().slice(0, 10)
    return { day, score: i === gapAt ? null : Math.min(100, base + Math.floor(i / 3)) }
  })
  return {
    days, today: '2026-12-11', deadline: '2027-03-15', team_target: 90, scope: 'mine',
    collecting_since: new Date(end - (days - 1) * 86400000).toISOString().slice(0, 10),
    teams: [
      { team_id: 41, team_name: PQC_TEAM_LONG, points: pts(40, 1) },
      { team_id: 7, team_name: 'Ödeme Sistemleri', points: pts(55) },
      { team_id: null, team_name: null, points: pts(80) },
    ],
    teams_total: 3, truncated: false,
    ...over,
  }
}

/** H yollarını kaydeder (mockPqc'den SONRA): takım puanı eğilimi (`status` ≠ 200 → o kodla hata). */
export async function mockPqcH(page, { status = 200, calls = null } = {}) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/team-scores', (route) => {
    const q = new URL(route.request().url()).searchParams
    if (calls) calls.push(Object.fromEntries(q))
    if (status !== 200) {
      return route.fulfill({ status, contentType: 'application/json',
        body: JSON.stringify({ success: false, code: status === 404 ? 'NOT_FOUND' : 'INTERNAL_ERROR', error: 'x' }) })
    }
    const days = Number(q.get('days')) || 30
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: pqcTeamScores(days) }) })
  })
}
