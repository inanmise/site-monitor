/**
 * Kuantum K-D inceleme düzeltmeleri (2026-12-31) — bileşen düzeyi:
 * - istisna yeniden okuma: liste 1000 kayıtta kesildiyse kayıt "silindi" sayılmaz (truncated);
 * - paylaşım / 7/24 okuyucusunda sorumlu + gerekçe gizli (people_hidden), atanmamış sorumlu "atanmadı";
 * - takım hızı rozetinin tetiği dokunmatikte 40 px;
 * - "Hatırlatma oluştur" tam listeyi her tıklamada yeniden okumaz (paylaşılan kopya).
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { screen, fireEvent, waitFor } from '@testing-library/react'
import { render } from './test-utils'

const perms = { remindersManage: true }

vi.mock('../api/client', () => ({
  api: {
    pqc: {
      exceptions: vi.fn(),
      target: vi.fn(),
    },
    reminders: {
      list: vi.fn(),
    },
  },
}))

vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: {},
    scope: null,
    canView: () => true,
    canEdit: (r) => (r === 'reminders.manage' ? perms.remindersManage : false),
    canExecute: () => false,
    refresh: () => {},
    loaded: true,
    failed: false,
  }),
  PermissionsProvider: ({ children }) => children,
}))

vi.mock('../components/reminders/ReminderDialog.jsx', () => ({
  default: ({ onClose }) => (
    <div data-slot="fake-reminder-dialog">
      <button type="button" onClick={onClose}>kapat</button>
    </div>
  ),
}))

import { api } from '../api/client'
import { readException } from '../components/pqc/roadmap/PqcExceptionDialog.jsx'
import PqcAcceptedRiskCard from '../components/pqc/roadmap/PqcAcceptedRiskCard.jsx'
import PqcExceptionRegister from '../components/pqc/roadmap/PqcExceptionRegister.jsx'
import PqcTeamPaceBadge from '../components/pqc/roadmap/PqcTeamPaceBadge.jsx'
import PqcReminderButton from '../components/pqc/roadmap/PqcReminderButton.jsx'
import { invalidateReminderData } from '../components/pqc/roadmap/reminderDataCache.js'

const t = (k, ...a) => (a.length ? `${k}(${a.join('|')})` : k)

beforeEach(() => {
  vi.clearAllMocks()
  invalidateReminderData()
  perms.remindersManage = true
})

describe('readException — kesilmiş liste silinmiş sayılmaz', () => {
  it('kayıt bulunursa found', async () => {
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [{ inventory_id: 7, domain: 'a.example.com' }] } })
    const r = await readException(7)
    expect(r.state).toBe('found')
    expect(r.item.domain).toBe('a.example.com')
  })

  it('tam liste ve kayıt yok → gone', async () => {
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [{ inventory_id: 1 }], truncated: false } })
    expect((await readException(7)).state).toBe('gone')
  })

  it('kesilmiş liste ve kayıt ilk kısımda yok → truncated (bilinmiyor)', async () => {
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [{ inventory_id: 1 }], truncated: true } })
    const r = await readException(7)
    expect(r.state).toBe('truncated')
    expect(r.item).toBeNull()
  })

  it('okunamadı / istisna → failed', async () => {
    api.pqc.exceptions.mockResolvedValue({ success: false, status: 503 })
    expect((await readException(7)).state).toBe('failed')
    api.pqc.exceptions.mockRejectedValue(new Error('ağ'))
    expect((await readException(7)).state).toBe('failed')
  })
})

describe('kabul edilmiş risk kartı — sorumlu gizli / atanmamış', () => {
  const card = (items) => ({
    accepted_risk: { count: items.length, expired: 0, no_longer_needed: 0, by_level: {}, items, items_total: items.length },
  })

  it('paylaşım okuyucusunda sorumlu adı yazılmaz, "gizli" denir', () => {
    render(<PqcAcceptedRiskCard lang="tr" t={t} data={card([
      { inventory_id: 1, domain: 'a.example.com', end_date: '2027-06-30', people_hidden: true,
        owner_name: null, owner_assigned: null, team_name: 'Takım A' },
    ])} />)
    const item = screen.getByText('a.example.com').closest('[data-slot="pqp-accepted-item"]')
    expect(item.textContent).toContain('pqx.f.ownerHidden')
    expect(item.textContent).not.toContain('pqx.f.ownerUnnamed')
  })

  it('sorumlu atanmamışsa "atanmadı" (silinmiş / adı okunamayan değil)', () => {
    render(<PqcAcceptedRiskCard lang="tr" t={t} data={card([
      { inventory_id: 2, domain: 'b.example.com', end_date: '2027-05-31', owner_assigned: false, owner_name: null },
    ])} />)
    const item = screen.getByText('b.example.com').closest('[data-slot="pqp-accepted-item"]')
    expect(item.textContent).toContain('pqx.f.ownerNone')
    expect(item.textContent).not.toContain('pqx.f.ownerDeleted')
  })
})

describe('istisna kayıt defteri — gizli gerekçe', () => {
  it('people_hidden satırında gerekçe yerine gizli notu, sorumlu gizli', async () => {
    api.pqc.exceptions.mockResolvedValue({
      success: true,
      data: {
        today: '2026-12-31',
        counts: { active: 2 },
        items: [
          { inventory_id: 1, domain: 'a.example.com', end_date: '2027-06-30', people_hidden: true,
            reason: null, owner_name: null, owner_assigned: null, can_edit: false },
          { inventory_id: 2, domain: 'b.example.com', end_date: '2027-06-30', reason: 'Tedarikçi geçişi bekleniyor',
            owner_name: 'Örnek Kişi', owner_assigned: true, owner_active: true, can_edit: true },
        ],
      },
    })
    render(<PqcExceptionRegister open onClose={() => {}} />)
    const rows = await screen.findAllByText((_, el) => el?.getAttribute?.('data-slot') === 'pqx-reg-item')
    expect(rows).toHaveLength(2)
    const hiddenRow = rows.find((r) => r.textContent.includes('a.example.com'))
    expect(hiddenRow.querySelector('[data-slot="pqx-reg-hidden"]')).not.toBeNull()
    expect(hiddenRow.querySelector('[data-slot="pqx-reg-owner"]').textContent).not.toContain('Örnek Kişi')
    const openRow = rows.find((r) => r.textContent.includes('b.example.com'))
    expect(openRow.querySelector('[data-slot="pqx-reg-hidden"]')).toBeNull()
    expect(openRow.textContent).toContain('Tedarikçi geçişi bekleniyor')
    expect(openRow.querySelector('[data-slot="pqx-reg-owner"]').textContent).toContain('Örnek Kişi')
  })
})

describe('takım hızı rozeti — dokunmatik tetik', () => {
  it('tetik düğmesi dokunmatikte en az 40 px', () => {
    render(<PqcTeamPaceBadge pace={{ verdict: 'behind', current: 3 }} teamName="Takım A" lang="tr" t={t} />)
    const badge = document.querySelector('[data-slot="pqp-team-pace"]')
    expect(badge).not.toBeNull()
    const trigger = badge.closest('button')
    expect(trigger).not.toBeNull()
    expect(trigger.className).toContain('pointer-coarse:min-h-10')
  })
})

describe('"Hatırlatma oluştur" — paylaşılan liste okuması', () => {
  it('iki düğme / iki tıklama tek liste isteği', async () => {
    api.reminders.list.mockResolvedValue({ success: true, data: { teams: [{ id: 5, can_write: true }], can_personal: true, items: [] } })
    render(
      <>
        <PqcReminderButton domain="a.example.com" teamId={5} targetDate="2027-03-15" today="2026-12-31" />
        <PqcReminderButton domain="b.example.com" teamId={5} targetDate="2027-03-15" today="2026-12-31" />
      </>,
    )
    const [first, second] = document.querySelectorAll('[data-slot="pqc-reminder-open"]')
    fireEvent.click(first)
    await screen.findByText('kapat')
    fireEvent.click(screen.getByText('kapat'))
    await waitFor(() => expect(screen.queryByText('kapat')).toBeNull())
    fireEvent.click(second)
    await screen.findByText('kapat')
    expect(api.reminders.list).toHaveBeenCalledTimes(1)
    expect(api.pqc.target).not.toHaveBeenCalled()
  })

  it('kayıt sonrası kopya silinir → sonraki tıklama yeniden okur', async () => {
    api.reminders.list.mockResolvedValue({ success: true, data: { teams: [], can_personal: true, items: [] } })
    render(<PqcReminderButton domain="a.example.com" teamId={5} targetDate="2027-03-15" today="2026-12-31" />)
    fireEvent.click(document.querySelector('[data-slot="pqc-reminder-open"]'))
    await screen.findByText('kapat')
    fireEvent.click(screen.getByText('kapat'))
    invalidateReminderData()
    fireEvent.click(document.querySelector('[data-slot="pqc-reminder-open"]'))
    await screen.findByText('kapat')
    expect(api.reminders.list).toHaveBeenCalledTimes(2)
  })

  it('yetki yoksa düğme çizilmez', () => {
    perms.remindersManage = false
    render(<PqcReminderButton domain="a.example.com" teamId={5} />)
    expect(document.querySelector('[data-slot="pqc-reminder-open"]')).toBeNull()
  })
})
