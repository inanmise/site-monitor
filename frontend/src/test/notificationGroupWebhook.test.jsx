import { describe, it, expect, vi, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { render, screen, fireEvent, waitFor } from './test-utils'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const state = vi.hoisted(() => ({ groups: [] }))

vi.mock('../api/client', () => ({
  formatDateSec: (v) => v ?? '',
  api: withApiFallback({
    notificationGroups: {
      list: vi.fn(async () => ({ success: true, data: { groups: state.groups, writable_team_ids: ['1'], team_emails: {} } })),
      create: vi.fn(async () => ({ success: true, data: {} })),
      update: vi.fn(async () => ({ success: true, data: {} })),
      history: vi.fn(async () => ({ success: true, data: { items: [], truncated: false, hidden: 0 } })),
    },
  }),
}))

const { api } = await import('../api/client')
const NotificationGroups = (await import('../components/admin/NotificationGroups.jsx')).default
const {
  MAX_WEBHOOK_URL, inferWebhookType, webhookFormOf, webhookPayload, webhookUrlProblem, workflowTypeMismatch,
  isSlackHost, knownHostType, urlChangePatch, webhookTypeConflict, webhookFormProblem,
} = await import('../components/admin/groupWebhookModel.js')

/**
 * Bildirim grubunun Teams / Slack kanalı (İ3 §9, 2026-12-03): adres YAZILIR ama hiç gösterilmez; gövdeye yalnız değişen kanal
 * alanları girer; istemci denetimi sunucunun kuralı (https + ana makine, boşluk yok, ≤ 2000); sunucu alan hatası alanın altında.
 */
const JAVA = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/NotificationGroupService.java'), 'utf8')
const WF = 'https://prod-1.westeurope.logic.azure.com/workflows/abc/triggers/manual/paths/invoke?sig=GIZLI'
const TEAMS = [{ id: 1, name: 'SY-A' }]
const group = (over = {}) => ({
  id: 10, team_id: 1, name: 'Ödeme Nöbetçi', emails: ['odeme@example.com'], is_default: false, active: true, can_write: true,
  has_webhook: false, webhook_type: null, webhook_host: null, ...over,
})

describe('groupWebhookModel', () => {
  it('üst sınır sunucuyla aynı', () => {
    expect(MAX_WEBHOOK_URL).toBe(Number(JAVA.match(/MAX_WEBHOOK_URL = (\d+)/)[1]))
  })

  it('istemci denetimi = sunucu kuralı', () => {
    expect(webhookUrlProblem('')).toBeNull()
    expect(webhookUrlProblem(WF)).toBeNull()
    expect(webhookUrlProblem('http://hooks.slack.com/x')).toBe('ng.webhook.errUrl')
    expect(webhookUrlProblem('https://kim:parola@a.example.com/')).toBe('ng.webhook.errUrl')
    expect(webhookUrlProblem('hooks.slack.com/x')).toBe('ng.webhook.errUrl')
    expect(webhookUrlProblem('https://a.example.com/a b')).toBe('ng.webhook.errSpace')
    expect(webhookUrlProblem(`https://a.example.com/${'x'.repeat(MAX_WEBHOOK_URL)}`)).toBe('ng.webhook.errLong')
  })

  it('tür adresten (sunucu ikizi)', () => {
    expect(inferWebhookType(WF)).toBe('TEAMS_WORKFLOW')
    expect(inferWebhookType('https://hooks.slack.com/services/T/B/c')).toBe('SLACK')
    expect(inferWebhookType('https://contoso.webhook.office.com/x')).toBe('TEAMS')
    expect(inferWebhookType('')).toBe('')
  })

  it('gövde yalnız değişen kanal alanları: yeni adres, kaldır, yalnız tür, hiçbiri', () => {
    const none = group()
    const had = group({ has_webhook: true, webhook_type: 'TEAMS', webhook_host: 'prod-1.westeurope.logic.azure.com' })
    expect(webhookPayload(webhookFormOf(none), none)).toEqual({})
    expect(webhookPayload(webhookFormOf(had), had)).toEqual({})
    expect(webhookPayload({ ...webhookFormOf(none), webhook_url: ` ${WF} ` }, none)).toEqual({ webhook_url: WF })
    expect(webhookPayload({ ...webhookFormOf(none), webhook_url: WF, webhook_type: 'SLACK' }, none))
      .toEqual({ webhook_url: WF, webhook_type: 'SLACK' })
    expect(webhookPayload({ ...webhookFormOf(had), webhook_clear: true }, had)).toEqual({ webhook_url: '' })
    expect(webhookPayload({ ...webhookFormOf(had), webhook_type: 'TEAMS_WORKFLOW' }, had)).toEqual({ webhook_type: 'TEAMS_WORKFLOW' })
    // kanalsız grupta yalnız tür anlamsız → gövdeye girmez; yeni grup (null) da aynı
    expect(webhookPayload({ ...webhookFormOf(none), webhook_type: 'SLACK' }, none)).toEqual({})
    expect(webhookPayload({ ...webhookFormOf(null), webhook_url: WF }, null)).toEqual({ webhook_url: WF })
    // form asla adresi önceden doldurmaz
    expect(webhookFormOf(had).webhook_url).toBe('')
  })

  it('kayıtlı Workflows kanalı Teams türündeyse uyarı (ana makineden)', () => {
    const had = group({ has_webhook: true, webhook_type: 'TEAMS', webhook_host: 'prod-1.westeurope.logic.azure.com' })
    expect(workflowTypeMismatch(webhookFormOf(had), had)).toBe(true)
    expect(workflowTypeMismatch({ ...webhookFormOf(had), webhook_type: 'TEAMS_WORKFLOW' }, had)).toBe(false)
    expect(workflowTypeMismatch({ ...webhookFormOf(had), webhook_clear: true }, had)).toBe(false)
  })
})

describe('groupWebhookModel — tür / ana makine (İ3 bağımsız inceleme #3)', () => {
  const SLACK = 'https://hooks.slack.com/services/T/B/c'
  const saved = (type, host) => group({ has_webhook: true, webhook_type: type, webhook_host: host })

  it('Slack ana makinesi = slack.com ya da alt alanı (sunucu isSlackHost ikizi)', () => {
    expect(isSlackHost('hooks.slack.com')).toBe(true)
    expect(isSlackHost('slack.com')).toBe(true)
    expect(isSlackHost('notslack.com')).toBe(false)
    expect(inferWebhookType('https://notslack.com/x')).toBe('TEAMS')
    expect(JAVA).toMatch(/h\.equals\("slack\.com"\) \|\| h\.endsWith\("\.slack\.com"\)/)
  })

  it('bilinmeyen ana makinede tür önerilmez (Slack uyumlu Mattermost türü korunur)', () => {
    expect(knownHostType('https://chat.example.com/hooks/abc')).toBe('')
    expect(knownHostType(SLACK)).toBe('SLACK')
    expect(knownHostType('https://contoso.webhook.office.com/x')).toBe('TEAMS')
    expect(knownHostType(WF)).toBe('TEAMS_WORKFLOW')
  })

  it('kayıtlı kanala yeni adres yazılınca tür adrese çekilir; elle seçilen tür korunur', () => {
    const f = webhookFormOf(saved('TEAMS', 'contoso.webhook.office.com'))
    expect(urlChangePatch(f, SLACK)).toEqual({ webhook_url: SLACK, webhook_type: 'SLACK' })
    expect(urlChangePatch({ ...f, webhook_type_touched: true }, SLACK)).toEqual({ webhook_url: SLACK })
    expect(urlChangePatch(f, 'https://chat.example.com/hooks/x')).toEqual({ webhook_url: 'https://chat.example.com/hooks/x' })
    // yeni grupta '' (adresten çıkar) değişmez — sunucu da çıkarır
    expect(urlChangePatch(webhookFormOf(null), SLACK)).toEqual({ webhook_url: SLACK })
  })

  it('çelişki = sunucunun 400 kuralı; değişmeyen eski kayıt denetlenmez', () => {
    const none = group()
    expect(webhookTypeConflict({ ...webhookFormOf(none), webhook_url: SLACK, webhook_type: 'TEAMS' }, none)).toBe('ng.webhook.errTypeSlack')
    expect(webhookTypeConflict({ ...webhookFormOf(none), webhook_url: WF, webhook_type: 'SLACK' }, none)).toBe('ng.webhook.errTypeTeams')
    expect(webhookTypeConflict({ ...webhookFormOf(none), webhook_url: SLACK, webhook_type: '' }, none)).toBeNull()
    expect(webhookTypeConflict({ ...webhookFormOf(none), webhook_url: 'https://chat.example.com/h', webhook_type: 'SLACK' }, none)).toBeNull()
    // kayıtlı Slack kanalında yalnız tür Teams'e çevrilirse çelişki
    const s = saved('SLACK', 'hooks.slack.com')
    expect(webhookTypeConflict({ ...webhookFormOf(s), webhook_type: 'TEAMS' }, s)).toBe('ng.webhook.errTypeSlack')
    // eski (yanlış) kayıt dokunulmadıkça ilgisiz düzenlemeyi kilitlemez
    const legacy = saved('TEAMS', 'hooks.slack.com')
    expect(webhookFormProblem(webhookFormOf(legacy), legacy)).toBeNull()
    expect(webhookFormProblem({ ...webhookFormOf(legacy), webhook_clear: true }, legacy)).toBeNull()
    expect(JAVA).toMatch(/isSlackHost\(host\) && !"SLACK"\.equals\(type\)/)
    expect(JAVA).toMatch(/isTeamsHost\(host\) && "SLACK"\.equals\(type\)/)
  })
})

describe('NotificationGroups — kanal alanı', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    state.groups = []
  })

  async function openEdit() {
    await screen.findByText('Ödeme Nöbetçi')
    pressMenuTrigger(screen.getByRole('button', { name: /Actions/i }))
    fireEvent.click(await screen.findByText(/^Edit$/))
    return await waitFor(() => { const s = document.querySelector('[data-slot="ng-webhook"]'); expect(s).not.toBeNull(); return s })
  }

  it('liste rozeti: kanallı grupta tür görünür, adres YOK', async () => {
    state.groups = [group({ has_webhook: true, webhook_type: 'TEAMS_WORKFLOW', webhook_host: 'prod-1.westeurope.logic.azure.com' })]
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    const badge = await waitFor(() => { const b = document.querySelector('[data-slot="ng-webhook-badge"]'); expect(b).not.toBeNull(); return b })
    expect(badge.getAttribute('data-type')).toBe('TEAMS_WORKFLOW')
    expect(document.body.textContent).not.toContain('/workflows/')
  })

  it('kanalsız grup: adres yazılınca yalnız webhook_url gider (+ ad değişmediyse ad yok)', async () => {
    state.groups = [group()]
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    await openEdit()
    fireEvent.change(document.querySelector('[data-slot="ng-webhook-url"]'), { target: { value: WF } })
    fireEvent.click(screen.getByRole('button', { name: /^Save$/ }))
    await waitFor(() => expect(api.notificationGroups.update).toHaveBeenCalledWith(10, { webhook_url: WF }))
  })

  it('geçersiz adres: hata alanın altında, Kaydet kapalı, istek GİTMEZ', async () => {
    state.groups = [group()]
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    const sec = await openEdit()
    const input = sec.querySelector('[data-slot="ng-webhook-url"]')
    fireEvent.change(input, { target: { value: 'http://hooks.slack.com/x' } })
    expect(input).toHaveAttribute('aria-invalid', 'true')
    expect(sec.textContent).toMatch(/https:\/\//)
    expect(screen.getByRole('button', { name: /^Save$/ })).toBeDisabled()
    expect(api.notificationGroups.update).not.toHaveBeenCalled()
  })

  it('kayıtlı kanal: adres gösterilmez; "Kanalı kaldır" → webhook_url "" gider; Vazgeç geri alır', async () => {
    state.groups = [group({ has_webhook: true, webhook_type: 'SLACK', webhook_host: 'hooks.slack.com' })]
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    const sec = await openEdit()
    expect(sec.querySelector('[data-slot="ng-webhook-url"]').value).toBe('')
    expect(sec.querySelector('[data-slot="ng-webhook-saved"]').textContent).toContain('hooks.slack.com')
    fireEvent.click(sec.querySelector('[data-slot="ng-webhook-clear"]'))
    expect(sec.querySelector('[data-slot="ng-webhook-url"]')).toBeNull()
    fireEvent.click(sec.querySelector('[data-slot="ng-webhook-undo"]'))
    expect(sec.querySelector('[data-slot="ng-webhook-url"]')).not.toBeNull()
    fireEvent.click(sec.querySelector('[data-slot="ng-webhook-clear"]'))
    fireEvent.click(screen.getByRole('button', { name: /^Save$/ }))
    await waitFor(() => expect(api.notificationGroups.update).toHaveBeenCalledWith(10, { webhook_url: '' }))
  })

  it('kayıtlı Teams kanalına Slack adresi: tür Slack olur ve gövdede tür Slack gider (Adaptive Card gitmez)', async () => {
    state.groups = [group({ has_webhook: true, webhook_type: 'TEAMS', webhook_host: 'contoso.webhook.office.com' })]
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    const sec = await openEdit()
    fireEvent.change(sec.querySelector('[data-slot="ng-webhook-url"]'), { target: { value: 'https://hooks.slack.com/services/T/B/c' } })
    fireEvent.click(screen.getByRole('button', { name: /^Save$/ }))
    await waitFor(() => expect(api.notificationGroups.update).toHaveBeenCalledWith(10,
      { webhook_url: 'https://hooks.slack.com/services/T/B/c', webhook_type: 'SLACK' }))
  })

  it('tür / ana makine çelişkisi: hata tür alanının altında, Kaydet kapalı, istek gitmez', async () => {
    state.groups = [group({ has_webhook: true, webhook_type: 'SLACK', webhook_host: 'hooks.slack.com' })]
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    const sec = await openEdit()
    // elle Teams seçilir (yeni adres yok) → kayıtlı Slack ana makinesiyle çelişir
    const combo = screen.getByRole('combobox', { name: /^Channel type/ })
    fireEvent.mouseDown(combo)
    fireEvent.mouseDown(await screen.findByRole('option', { name: /legacy connector/ }))
    await waitFor(() => expect(sec.textContent).toContain('This is a Slack address'))
    expect(screen.getByRole('button', { name: /^Save$/ })).toBeDisabled()
    expect(api.notificationGroups.update).not.toHaveBeenCalled()
  })

  it('sunucu alan hatası (webhook_url) alanın altında, genel bant değil', async () => {
    state.groups = [group()]
    api.notificationGroups.update.mockResolvedValueOnce({ success: false, status: 400, code: 'VALIDATION_FAILED',
      field: 'webhook_url', error: 'Kanal adresi geçersiz (sunucu)' })
    render(<NotificationGroups teams={TEAMS} systemRole="USER" />)
    const sec = await openEdit()
    fireEvent.change(sec.querySelector('[data-slot="ng-webhook-url"]'), { target: { value: 'https://hooks.slack.com/services/T/B/c' } })
    fireEvent.click(screen.getByRole('button', { name: /^Save$/ }))
    expect(await waitFor(() => { expect(sec.textContent).toContain('Kanal adresi geçersiz (sunucu)'); return true })).toBe(true)
    expect(sec.querySelector('[data-slot="ng-webhook-url"]')).toHaveAttribute('aria-invalid', 'true')
  })
})
