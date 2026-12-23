import { describe, it, expect, vi } from 'vitest'
import { render } from './test-utils.jsx'
import InboxRow from '../components/inbox/InboxRow.jsx'

/**
 * "Görevlerim" `reminder_due` satırı (2026-12-24 düzeltmesi): sunucu `sub` = bitiş GÜNÜ (İstanbul yyyy-MM-dd), `at` = bitiş
 * ANI (UTC `…Z`). Zaman çizgisi `at`'ın ilk 10 karakterini okuyordu: 24 Aralık 01:30 İstanbul = 23 Aralık 22:30 UTC → bir gün
 * erken gösteriyordu; özet de ham ISO günü yazıyordu.
 */
const IT = {
  key: 'reminder_due:7', kind: 'reminder_due', title: 'SSL sözleşmesi yenile', sub: '2026-12-24',
  at: '2026-12-23T22:30:00Z', tab: 'reminders', params: { rm_id: '7' },
}
const props = (over = {}) => ({
  it: IT, unread: true, onOpen: vi.fn(), onOpenMonitor: vi.fn(), onMarkRead: vi.fn(), onDismiss: vi.fn(), ...over,
})

describe('InboxRow — reminder_due günü', () => {
  it('bitiş günü İstanbul günüdür (sub), UTC anının günü değil; ham ISO gösterilmez', () => {
    const { container } = render(<InboxRow {...props()} />)
    const time = container.querySelector('[data-slot="inbox-row-time"]')?.textContent || ''
    expect(time).toMatch(/24/)
    expect(time).toMatch(/Dec/)
    expect(time).not.toMatch(/23 Dec/)
    expect(container.textContent).not.toContain('2026-12-24')
    expect(container.textContent).not.toContain('2026-12-23')
  })

  it('sub okunamazsa gün uydurulmaz (zaman çizgisi ham ISO yazmaz)', () => {
    const { container } = render(<InboxRow {...props({ it: { ...IT, sub: null } })} />)
    expect(container.textContent).not.toContain('2026-12-23T22:30')
  })
})
