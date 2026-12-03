import { describe, it, expect } from 'vitest'
import { render, screen } from './test-utils.jsx'
import { readJavaMain, readJavaTest } from './helpers/javaTable.js'
import { useT } from '../i18n/index.jsx'
import {
  WEBHOOK_TYPES, looksLikeWorkflowsUrl, webhookStatusKind, webhookTypeLabel, WebhookStatusBadge, STATUS_KEYS,
} from '../components/admin/webhookTypes.jsx'

/**
 * İ3 §3 (2026-12-03): Teams Workflows biçimi + 202 dürüstlüğü — ön yüz sözlüğü sunucuyla aynı (kaynak okuyan kapı).
 */
describe('webhookTypes — sunucuyla aynı kurallar', () => {
  it('tür listesi WebhookService.TYPES ile aynı sırada', () => {
    const src = readJavaMain('service/WebhookService.java')
    const m = src.match(/TYPES = List\.of\(([^)]*)\)/)
    expect(m).toBeTruthy()
    const javaTypes = m[1].split(',').map((x) => x.trim()).map((x) => (x === 'TYPE_TEAMS_WORKFLOW' ? 'TEAMS_WORKFLOW' : x.replace(/"/g, '')))
    expect(WEBHOOK_TYPES).toEqual(javaTypes)
  })

  it('Workflows adresi tanıma — Java testindeki tabloyla birebir', () => {
    const src = readJavaTest('service/WebhookServiceTest.java')
    const block = src.slice(src.indexOf('void looksLikeWorkflowsUrl_table') - 1200, src.indexOf('void looksLikeWorkflowsUrl_table'))
    const rows = [...block.matchAll(/"([^"]+),\s*(true|false)"/g)]
    expect(rows.length).toBeGreaterThanOrEqual(6)
    for (const [, url, expected] of rows) {
      expect(looksLikeWorkflowsUrl(url), url).toBe(expected === 'true')
    }
  })

  it('durum sınıfı: SENT / ACCEPTED (202) / FAILED / SKIPPED; bilinmeyen null', () => {
    expect(webhookStatusKind('SENT')).toBe('sent')
    expect(webhookStatusKind('ACCEPTED: 202 — kanal teslimi doğrulanamadı')).toBe('accepted')
    expect(webhookStatusKind('FAILED: HTTP 404')).toBe('failed')
    expect(webhookStatusKind('SKIPPED: aynı webhook')).toBe('skipped')
    expect(webhookStatusKind('')).toBeNull()
    expect(webhookStatusKind('X')).toBeNull()
    expect(Object.values(STATUS_KEYS).every((k) => !/fail|error/i.test(k))).toBe(true)
  })
})

function Probe({ status, type }) {
  const t = useT()
  return (
    <div>
      <WebhookStatusBadge t={t} status={status} />
      <span data-testid="type">{webhookTypeLabel(t, type)}</span>
    </div>
  )
}

describe('WebhookStatusBadge', () => {
  it('202 kabulü bilgi tonunda "teslim doğrulanamadı" der — yeşil "Gönderildi" değil', () => {
    const { container } = render(<Probe status="ACCEPTED: 202 — kanal teslimi doğrulanamadı" type="TEAMS_WORKFLOW" />)
    const badge = container.querySelector('[data-slot="webhook-status"]')
    expect(badge.getAttribute('data-kind')).toBe('accepted')
    expect(badge.className).not.toMatch(/text-success/)
    expect(badge.textContent).toMatch(/doğrulanamadı|not confirmed/)
    expect(screen.getByTestId('type').textContent).toMatch(/Workflows/)
  })

  it('SENT yeşil; bilinmeyen / boş tür Teams sayılır', () => {
    const { container } = render(<Probe status="SENT" type={null} />)
    const badge = container.querySelector('[data-slot="webhook-status"]')
    expect(badge.getAttribute('data-kind')).toBe('sent')
    expect(badge.className).toMatch(/text-success/)
    expect(screen.getByTestId('type').textContent).toMatch(/Teams/)
  })
})
