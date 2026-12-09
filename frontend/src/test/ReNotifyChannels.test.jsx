import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import ReNotifyConfirmModal from '../components/admin/alerts/ReNotifyConfirmModal.jsx'

/**
 * Tekrar bildir onayı — GRUP Teams / Slack KANALI (İ3 bağımsız inceleme #2, 2026-12-03). Gönderim grubun kanalına da
 * yazar; önizleme de onu satır olarak gösterir (önizleme = gönderim): grup adı + tür + ana makine, ADRES yok. Satır
 * çıkarılabilir (`excludeChannels`), seçim sayısına girer; e-posta kapalıysa kanal satırı da yok.
 */
const LONG_GROUP = 'Dijital Kanallar Operasyon Nöbet Grubu (Ankara / Bölge Müdürlüğü / Gece Vardiyası)'
const EMAILS = [{ email: 'takim-a@example.com', name: 'Takım A', role: 'Takım maili', kind: 'TEAM' }]
const WEBHOOK = { channel_enabled: true, block_reason: null, recipients: [] }
const CHANNELS = [
  { group_id: 41, group_name: LONG_GROUP, type: 'TEAMS_WORKFLOW', host: 'prod-12.westeurope.logic.azure.com' },
  { group_id: 42, group_name: 'Ağ Ekibi', type: 'SLACK', host: 'hooks.slack.com' },
]
const draw = (props = {}) => render(<ReNotifyConfirmModal domain="ornek.example.com" recipients={EMAILS} webhook={WEBHOOK}
  channels={CHANNELS} sending={false} onSend={() => {}} onClose={() => {}} {...props} />)
const totalCh = (all, mails, push, ch) => EN['alh.renotifyModal.selectedTotalCh']
  .replace('{0}', String(all)).replace('{1}', String(mails)).replace('{2}', String(push)).replace('{3}', String(ch))

describe('ReNotifyConfirmModal — grup kanalı', () => {
  it('kanal satırları: grup adı (sarar), tür etiketi, ana makine; adres hiçbir yerde yok', () => {
    draw()
    const section = document.querySelector('[data-slot="renotify-channels"]')
    expect(section).not.toBeNull()
    expect(section).toHaveTextContent(EN['alh.renotifyModal.channelSection'])
    const name = screen.getByText(LONG_GROUP)
    expect(name.className).toMatch(/overflow-wrap:anywhere/)
    expect(name.className).not.toMatch(/truncate/)
    expect(section).toHaveTextContent(EN['webhook.type.TEAMS_WORKFLOW'])
    expect(section).toHaveTextContent(EN['webhook.type.SLACK'])
    expect([...document.querySelectorAll('[data-slot="renotify-channel-host"]')].map((e) => e.textContent))
      .toEqual(['prod-12.westeurope.logic.azure.com', 'hooks.slack.com'])
    expect(document.body.textContent).not.toMatch(/https?:\/\//)
  })

  it('kanal seçim sayısına girer; çıkarılan kanal excludeChannels ile gider', () => {
    const onSend = vi.fn()
    draw({ onSend })
    expect(screen.getByText(totalCh(3, 1, 0, 2))).toBeInTheDocument()
    fireEvent.click(screen.getByRole('checkbox', { name: /Ağ Ekibi/ }))
    expect(screen.getByText(totalCh(2, 1, 0, 1))).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: EN['alh.renotifyModal.send'] }))
    expect(onSend).toHaveBeenCalledWith([], [], { pushCount: 0, channelCount: 1, excludeChannels: [42] })
  })

  it('yalnız kanal kaldığında Gönder açık; hepsi çıkarılınca kapanır', () => {
    draw()
    fireEvent.click(screen.getByRole('checkbox', { name: /takim-a@example\.com/ }))
    const send = screen.getByRole('button', { name: EN['alh.renotifyModal.send'] })
    expect(send).toBeEnabled()
    fireEvent.click(screen.getByRole('checkbox', { name: new RegExp(LONG_GROUP.slice(0, 20)) }))
    fireEvent.click(screen.getByRole('checkbox', { name: /Ağ Ekibi/ }))
    expect(send).toBeDisabled()
  })

  it('izlemenin e-postası kapalıysa kanal satırı yok (kanal takım postasının parçası)', () => {
    draw({ emailBlockReason: 'SKIPPED_MONITOR_OFF' })
    expect(document.querySelector('[data-slot="renotify-channels"]')).toBeNull()
  })

  it('adresi okunamayan kanal (readable: false): seçilemez, sayılmaz, nedeni söylenir; tek kalan oysa Gönder kapalı', () => {
    draw({ recipients: [], channels: [{ group_id: 41, group_name: LONG_GROUP, type: 'TEAMS', host: 'x.webhook.office.com', readable: false }] })
    const box = screen.getByRole('checkbox', { name: new RegExp(LONG_GROUP.slice(0, 20)) })
    expect(box).toBeDisabled()
    expect(box).not.toBeChecked()
    expect(document.querySelector('[data-slot="renotify-channel-unreadable"]'))
      .toHaveTextContent(EN['alh.renotifyModal.channelUnreadable'])
    expect(screen.getByText(totalCh(0, 0, 0, 0))).toBeInTheDocument()
    expect(screen.getByRole('button', { name: EN['alh.renotifyModal.send'] })).toBeDisabled()
  })

  it('alan yoksa (eski sunucu) bölüm yok, sayım eski metin', () => {
    draw({ channels: undefined })
    expect(document.querySelector('[data-slot="renotify-channels"]')).toBeNull()
    expect(screen.getByText(EN['alh.renotifyModal.selectedTotal'].replace('{0}', '1').replace('{1}', '1').replace('{2}', '0'))).toBeInTheDocument()
  })
})
