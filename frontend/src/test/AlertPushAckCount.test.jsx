import { describe, it, expect } from 'vitest'
import { render } from './test-utils.jsx'
import AlertNotificationsPanel, { ACK_PUSH_TRIGGER } from '../components/admin/alerts/AlertNotifications.jsx'

/**
 * Sahiplenme bildirimi push'u (İ1 inceleme L7, 2026-12-03) alarmın İLETİLDİĞİ sayılmaz: bildirim bölümünün başlığındaki
 * "N gönderim / M atlandı" yalnız alarm push partilerini sayar; sahiplenme partileri ayrı sayaçta ("N sahiplenme bildirimi")
 * ve listede kendi tetik etiketiyle durur.
 */
const row = (id, trigger, status, username) => ({ id, trigger, status, username, message: 'm', sent_at: '2026-12-03T08:00:00' })

function header() {
  return document.querySelector('[data-slot="alert-notifications"]').textContent
}

describe('AlertNotificationsPanel — sahiplenme push sayımı', () => {
  it('sunucu tetiğiyle aynı sabit', () => {
    expect(ACK_PUSH_TRIGGER).toBe('ACK')
  })

  it('ACK partileri "gönderim" sayısına girmez, ayrı sayaçta görünür', () => {
    render(<AlertNotificationsPanel history={[]} loadingHistory={false} loadFailed={false} alertLevel="HIGH" pushGroups={[
      [row(1, 'OPEN', 'SENT', 'ayse'), row(2, 'OPEN', 'SENT', 'ali')],
      [row(3, 'ACK', 'SENT', 'mehmet')],
      [row(4, 'ACK', 'SENT', 'zeynep')],
    ]} />)
    const text = header()
    expect(text).toMatch(/1 sends|1 gönderim/)
    expect(text).not.toMatch(/3 sends|3 gönderim/)
    const ack = document.querySelector('[data-slot="push-ack-count"]')
    expect(ack).not.toBeNull()
    expect(ack.textContent).toMatch(/2/)
  })

  it('ACK partisi yoksa ayrı sayaç çizilmez; atlanan alarm partisi "atlandı"da kalır', () => {
    render(<AlertNotificationsPanel history={[]} loadingHistory={false} loadFailed={false} alertLevel="HIGH" pushGroups={[
      [row(1, 'OPEN', 'SENT', 'ayse')],
      [row(2, 'RE_ALERT', 'SKIPPED_REALERT_OFF', '-')],
    ]} />)
    expect(document.querySelector('[data-slot="push-ack-count"]')).toBeNull()
    expect(header()).toMatch(/1 skipped|1 atlandı/)
  })

  it('yalnız sahiplenme partisi varsa alarm "gönderim" sayısı 0 kalır', () => {
    render(<AlertNotificationsPanel history={[]} loadingHistory={false} loadFailed={false} alertLevel="HIGH" pushGroups={[
      [row(3, 'ACK', 'SENT', 'mehmet')],
    ]} />)
    expect(header()).toMatch(/0 sends|0 gönderim/)
    expect(header()).not.toMatch(/skipped|atlandı/)
  })
})
