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

/** `/api/pqc/series` yanıtı: `days` günlük nokta (kritik + riskli azalan), son gün 2026-12-11. */
export function pqcSeries(days = 30, over = {}) {
  const points = []
  const end = Date.UTC(2026, 11, 11)
  for (let i = days - 1; i >= 0; i--) {
    const d = new Date(end - i * 86400000).toISOString().slice(0, 10)
    const k = days - 1 - i
    points.push({ day: d, ...lv({ CRITICAL: Math.max(3, 9 - Math.floor(k / 5)), RISK: Math.max(12, 20 - Math.floor(k / 4)),
      PARTIAL: 4, READY: 10 + Math.floor(k / 3), UNKNOWN: 3, NOT_APPLICABLE: 2 }) })
  }
  return { points, collecting_since: points[0]?.day ?? null, deadline: '2027-03-15', days, today: '2026-12-11', scope: 'mine', ...over }
}

export async function mockPqc(page, { data = pqcOverview(), status = 200, calls = null, series = pqcSeries(90), seriesStatus = 200 } = {}) {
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
