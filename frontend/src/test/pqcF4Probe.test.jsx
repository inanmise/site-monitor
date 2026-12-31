import { describe, it, expect, vi, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { render, screen, fireEvent } from './test-utils.jsx'
import { ST, STARTTLS_DIALECTS, buildSslGroups } from '../components/certmodal/sslModel.js'
import { privatePkiView } from '../components/pqc/pqcPageModel.js'
import { PQC_REASONS } from '../components/pqc/pqcModel.js'
import { REASON_TARGET } from '../components/pqc/pqcFixModel.js'
import { healthyPreview } from './helpers/sslPreviewFixture.js'
import PqcPage from '../components/pqc/PqcPage.jsx'
import SslCheckerPanel from '../components/SslCheckerPanel.jsx'
import { pqcOverview } from '../../e2e/support/pqcMocks.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Kuantum geçişi paket F4 (2026-12-12): STARTTLS uçlarının PQ ölçümü, büyük ClientHello uyumu ve özel PKI envanteri.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { overview: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const rowOf = (groups, key) => groups.flatMap((g) => g.rows).find((r) => r.key === key)
const JAVA = (p) => readFileSync(path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor', p), 'utf8')

const PRIVATE_PKI = {
  total: 9, groups_total: 52, truncated: true,
  groups: [
    { issuer: 'Kurum İçi Uzun Adlı Veren Sertifika Otoritesi – Bölge Müdürlükleri Ortak Alt CA 2024', issuer_dn: 'CN=x',
      count: 7, domains: ['a.corp', 'b.corp', 'c.corp', 'd.corp', 'e.corp'], domains_more: 2,
      teams: ['Altyapı Hizmetleri'], teams_total: 1, teamless: 3 },
    { issuer: null, issuer_dn: null, count: 2, domains: ['x.corp'], domains_more: 1, teams: [], teams_total: 0, teamless: 0 },
  ],
}

describe('paket F4 — sözleşmeler', () => {
  it('yeni neden listenin sonunda, yapılandırma hedefli, TR/EN metinleri var', () => {
    // paket K-A (2026-12-25) sonrasına üç neden ekledi; F4'ün nedeni onlardan önce kalır
    expect(PQC_REASONS.indexOf('LARGE_HELLO_DROPPED')).toBe(PQC_REASONS.indexOf('PQ_DRAFT_GROUP') - 1)
    expect(REASON_TARGET.LARGE_HELLO_DROPPED).toBe('config')
    for (const dict of [TR, EN]) {
      for (const k of ['pqc.reason.LARGE_HELLO_DROPPED', 'pqc.fix.reason.LARGE_HELLO_DROPPED.why',
        'pqc.fix.reason.LARGE_HELLO_DROPPED.do', 'sslv.check.pqhello', 'sslv.pqhello.failed', 'sslv.check.pqstarttls',
        'sslv.pqstarttls.dialect', 'sslv.pqkex.proxyStarttls']) {
        expect(dict[k], k).toBeTruthy()
      }
    }
  })

  it('STARTTLS lehçeleri sunucu enum\'u ile aynı', () => {
    const src = JAVA('service/crypto/StartTlsPreamble.java')
    const m = src.match(/enum Protocol \{([^}]*)\}/)
    expect(m[1].split(',').map((s) => s.trim())).toEqual(STARTTLS_DIALECTS)
  })
})

describe('paket F4 — SSL sekmesi satırları', () => {
  it('büyük ClientHello düşüyor → öneri satırı (uyarı); ok / yok → satır yok', () => {
    const failed = buildSslGroups(healthyPreview({ pq_key_exchange: 'UNKNOWN', pq_hello_compat: 'failed' }))
    expect(rowOf(failed, 'pqhello')).toMatchObject({ status: ST.WARN, textKey: 'sslv.pqhello.failed', advice: true })
    expect(rowOf(buildSslGroups(healthyPreview({ pq_key_exchange: 'SUPPORTED', pq_hello_compat: 'ok' })), 'pqhello')).toBeUndefined()
    expect(rowOf(buildSslGroups(healthyPreview()), 'pqhello')).toBeUndefined()
  })

  it('STARTTLS lehçesi bilgi satırı (payda dışı); vekil → ölçülmedi, asla yeşil değil', () => {
    const smtp = buildSslGroups(healthyPreview({ pq_key_exchange: 'SUPPORTED', pq_starttls: 'SMTP' }))
    expect(rowOf(smtp, 'pqstarttls')).toMatchObject({ status: ST.INFO, value: 'SMTP' })
    const proxy = buildSslGroups(healthyPreview({ pq_starttls: 'PROXY' }))
    expect(rowOf(proxy, 'pqkex')).toMatchObject({ status: ST.UNKNOWN, textKey: 'sslv.pqkex.proxyStarttls' })
    expect(rowOf(proxy, 'pqstarttls')).toBeUndefined()
    expect(rowOf(buildSslGroups(healthyPreview({ pq_starttls: 'BOGUS' })), 'pqstarttls')).toBeUndefined()
  })
})

describe('paket F4 — özel PKI envanteri', () => {
  it('model: blok yoksa null; sayılar, örnekler, "+N" ve bozuk değerler', () => {
    expect(privatePkiView({})).toBeNull()
    expect(privatePkiView(null)).toBeNull()
    const v = privatePkiView({ private_pki: PRIVATE_PKI })
    expect(v.total).toBe(9)
    expect(v.groupsMore).toBe(50)
    expect(v.groups[0]).toMatchObject({ count: 7, domainsMore: 2, teamless: 3, teamsMore: 0 })
    expect(v.groups[1].issuer).toBeNull()
    const broken = privatePkiView({ private_pki: { total: 'x', groups: [{ domains: [1, '', 'ok.corp'], teams: null }] } })
    expect(broken.total).toBeNull()
    expect(broken.groups[0].domains).toEqual(['ok.corp'])
    expect(broken.groups[0].teams).toEqual([])
  })

  beforeEach(() => { api.pqc.overview.mockReset() })

  it('sayfa: bilgi etiketiyle grup kartları, uzun ad sarar, alan adı sertifika penceresini açar', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview({ private_pki: PRIVATE_PKI }) })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    const card = document.querySelector('[data-slot="pqp-private"]')
    expect(card).not.toBeNull()
    expect(card.querySelector('[data-slot="pqp-private-info"]')).toHaveTextContent('Information')
    expect(card).toHaveTextContent("Chrome's 15 March 2027 rule does not apply")
    expect(card.querySelectorAll('[data-slot="pqp-private-group"]')).toHaveLength(2)
    expect(card).toHaveTextContent('Issuing CA could not be read')
    expect(card.querySelector('[data-slot="pqp-private-groups-more"]')).toHaveTextContent('50')
    expect(card.querySelector('[data-slot="pqp-private-teams"]')).toHaveTextContent('Altyapı Hizmetleri · No team: 3')
    expect(card.querySelectorAll('[data-slot="pqp-private-domains-more"]')[0]).toHaveTextContent('+2 more')
    expect(card.innerHTML).not.toMatch(/truncate|line-clamp/)
    const seen = []
    const h = (e) => seen.push(e.detail)
    window.addEventListener('sm:navigate', h)
    try {
      fireEvent.click(card.querySelector('[data-slot="pqp-private-domain"]'))
      expect(seen.at(-1)).toEqual({ tab: 'dashboard', params: { domain: 'a.corp', open: 'cert' } })
    } finally { window.removeEventListener('sm:navigate', h) }
  })

  it('özel kök yok → nötr not; eski sunucu (blok yok) → bölüm çizilmez', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview({ private_pki: { total: 0, groups: [], groups_total: 0 } }) })
    const { unmount } = render(<PqcPage />)
    await screen.findByText('94 days left')
    expect(document.querySelector('[data-slot="pqp-private-none"]')).not.toBeNull()
    unmount()
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    expect(document.querySelector('[data-slot="pqp-private"]')).toBeNull()
  })
})

describe('paket F4 — STARTTLS ucunun bağlantı hatası kartı', () => {
  it('hata kartı STARTTLS açıklamasını ve kuantum satırlarını gösterir; düz hata kartında yok', () => {
    const err = healthyPreview({ status: 'error', error_class: 'SSL', error: 'Unsupported or unrecognized SSL message',
      port: 587, pq_starttls: 'SMTP', pq_key_exchange: 'UNKNOWN', tls13_supported: true, pq_hello_compat: 'failed' })
    const { unmount } = render(<SslCheckerPanel data={err} onRecheck={() => {}} />)
    expect(document.querySelector('[data-slot="ssl-error"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="ssl-error-starttls"]')).toHaveTextContent('does not speak STARTTLS')
    const checks = [...document.querySelectorAll('[data-slot="ssl-check"]')].map((n) => n.getAttribute('data-check'))
    expect(checks).toEqual(['pqkex', 'pqhello', 'pqstarttls'])
    unmount()
    render(<SslCheckerPanel data={healthyPreview({ status: 'error', error_class: 'NETWORK', error: 'Connection refused' })}
      onRecheck={() => {}} />)
    expect(document.querySelector('[data-slot="ssl-error-starttls"]')).toBeNull()
    expect(document.querySelector('[data-slot="ssl-check"]')).toBeNull()
  })
})
