/**
 * Kuantum K-D — risk kabulü / istisna penceresi (bileşen düzeyi, 2026-12-31): yeni kayıt, alan hataları, yalnız
 * değişen alanlar, eşzamanlı değişiklik bandı + son hâli yükleme, zaten var olan istisna, sorumlu listesi okunamadı,
 * pasif sorumlu, silme, sonucu bilinmeyen istek.
 */
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { fireEvent, waitFor, within } from '@testing-library/react'
import { render } from './test-utils'

vi.mock('../api/client', () => ({
  api: {
    pqc: {
      exceptions: vi.fn(),
      exceptionCreate: vi.fn(),
      exceptionSave: vi.fn(),
      exceptionDelete: vi.fn(),
    },
    teams: { members: vi.fn() },
    users: { directory: vi.fn() },
  },
}))

import { api } from '../api/client'
import PqcExceptionDialog from '../components/pqc/roadmap/PqcExceptionDialog.jsx'

const TODAY = '2026-12-31'
const MEMBERS = {
  success: true,
  data: {
    members: [
      { id: 11, username: 'ayse', display_name: 'Ayşe Yılmaz (Kart Ödeme Altyapıları ve Kuantum Geçişi Müdürlüğü)', active: true },
      { id: 12, username: 'mehmet', display_name: 'Mehmet Demir', active: true },
      { id: 13, username: 'pasif', display_name: 'Pasif Kişi', active: false },
    ],
  },
}
const STORED = {
  inventory_id: 41,
  domain: 'odeme.example.com',
  team_id: 5,
  team_name: 'Kart Ödeme',
  reason: 'Tedarikçi yeni zinciri Mart sonunda verecek.',
  owner_user_id: 11,
  owner_name: 'Ayşe Yılmaz',
  end_date: '2027-06-30',
  version: 3,
  can_edit: true,
}

const slot = (name) => document.querySelector(`[data-slot="${name}"]`)

function renderDialog(props = {}) {
  const onClose = vi.fn()
  const onSaved = vi.fn()
  const view = render(
    <PqcExceptionDialog today={TODAY} onClose={onClose} onSaved={onSaved}
      target={{ domain: 'yeni.example.com', teamId: 5, teamName: 'Kart Ödeme', level: 'CRITICAL' }} {...props} />,
  )
  return { ...view, onClose, onSaved }
}

async function confirmDialog() {
  await waitFor(() => expect(slot('alert-dialog-content')).not.toBeNull())
  return slot('alert-dialog-content')
}

async function ownersReady() {
  await waitFor(() => expect(slot('pqx-owner').querySelectorAll('option').length).toBeGreaterThan(1))
}

beforeEach(() => {
  vi.clearAllMocks()
  api.teams.members.mockResolvedValue(MEMBERS)
  api.users.directory.mockResolvedValue({ success: true, data: [{ id: 21, username: 'genel', display_name: 'Genel Kişi', active: true }] })
})

describe('yeni risk kabulü', () => {
  it('takımın etkin üyelerini listeler, boş form kaydedilmez, alan hataları alanın altında', async () => {
    renderDialog()
    expect(slot('pqx-dialog').getAttribute('data-mode')).toBe('new')
    await ownersReady()
    const opts = [...slot('pqx-owner').querySelectorAll('option')].map((o) => o.textContent)
    expect(opts.some((o) => o.includes('Mehmet Demir'))).toBe(true)
    expect(opts.some((o) => o.includes('Pasif Kişi'))).toBe(false)
    expect(api.teams.members).toHaveBeenCalledWith(5)

    fireEvent.click(slot('pqx-save'))
    expect(document.getElementById('pqx-reason-err')).not.toBeNull()
    expect(document.getElementById('pqx-owner_user_id-err')).not.toBeNull()
    expect(document.getElementById('pqx-end_date-err')).not.toBeNull()
    expect(api.pqc.exceptionCreate).not.toHaveBeenCalled()

    fireEvent.change(slot('pqx-reason'), { target: { value: 'Yazılım üreticisi güncellemeyi bekliyor' } })
    expect(document.getElementById('pqx-reason-err')).toBeNull()
  })

  it('geçerli form alan adıyla oluşturulur, pencere kapanır ve liste yenilenir', async () => {
    api.pqc.exceptionCreate.mockResolvedValue({ success: true, data: { inventory_id: 99 } })
    const { onClose, onSaved } = renderDialog()
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: '  Üretici yamayı Şubat sonunda verecek  ' } })
    fireEvent.change(slot('pqx-owner'), { target: { value: '12' } })
    fireEvent.change(slot('pqx-end'), { target: { value: '2027-03-01' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(api.pqc.exceptionCreate).toHaveBeenCalledWith({
      domain: 'yeni.example.com', reason: 'Üretici yamayı Şubat sonunda verecek', owner_user_id: '12', end_date: '2027-03-01',
    })
    expect(onSaved).toHaveBeenCalled()
  })

  it('takımsız kayıtta etkin kullanıcı dizini okunur', async () => {
    renderDialog({ target: { domain: 'takimsiz.example.com', teamId: null } })
    await ownersReady()
    expect(api.users.directory).toHaveBeenCalled()
    expect(api.teams.members).not.toHaveBeenCalled()
  })

  it('bitiş günü geçmişte ya da iki yıldan uzaksa reddedilir', async () => {
    renderDialog()
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'gerekçe' } })
    fireEvent.change(slot('pqx-owner'), { target: { value: '11' } })
    fireEvent.change(slot('pqx-end'), { target: { value: '2026-12-01' } })
    fireEvent.click(slot('pqx-save'))
    expect(document.getElementById('pqx-end_date-err')).not.toBeNull()
    fireEvent.change(slot('pqx-end'), { target: { value: '2029-06-01' } })
    fireEvent.click(slot('pqx-save'))
    expect(document.getElementById('pqx-end_date-err')).not.toBeNull()
    expect(api.pqc.exceptionCreate).not.toHaveBeenCalled()
  })

  it('zaten var olan istisna: kayıt okunur, düzenleme kipine geçilir ve not gösterilir', async () => {
    api.pqc.exceptionCreate.mockResolvedValue({ success: false, status: 409, code: 'PQC_EXCEPTION_EXISTS', inventory_id: 41 })
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [STORED] } })
    const { onClose } = renderDialog()
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'gerekçe' } })
    fireEvent.change(slot('pqx-owner'), { target: { value: '11' } })
    fireEvent.change(slot('pqx-end'), { target: { value: '2027-03-01' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(slot('pqx-exists')).not.toBeNull())
    expect(slot('pqx-dialog').getAttribute('data-mode')).toBe('edit')
    expect(slot('pqx-reason').value).toBe(STORED.reason)
    expect(onClose).not.toHaveBeenCalled()
  })

  it('zaten var olan istisna okunamazsa pencere açık kalır, kayıt düzenleme kipine geçmez', async () => {
    api.pqc.exceptionCreate.mockResolvedValue({ success: false, status: 409, code: 'PQC_EXCEPTION_EXISTS', inventory_id: 41, error: 'Bu sertifikanın risk kabulü var.' })
    api.pqc.exceptions.mockResolvedValue({ success: false, status: 503 })
    const { onClose } = renderDialog()
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'gerekçe' } })
    fireEvent.change(slot('pqx-owner'), { target: { value: '11' } })
    fireEvent.change(slot('pqx-end'), { target: { value: '2027-03-01' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(api.pqc.exceptions).toHaveBeenCalled())
    await waitFor(() => expect(slot('pqx-save').disabled).toBe(false))
    expect(slot('pqx-dialog').getAttribute('data-mode')).toBe('new')
    expect(onClose).not.toHaveBeenCalled()
  })

  it('sunucu alan hatası ilgili alanın altına yazılır', async () => {
    api.pqc.exceptionCreate.mockResolvedValue({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'end_date', error: 'Bitiş günü geçersiz.' })
    renderDialog()
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'gerekçe' } })
    fireEvent.change(slot('pqx-owner'), { target: { value: '11' } })
    fireEvent.change(slot('pqx-end'), { target: { value: '2027-03-01' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(document.getElementById('pqx-end_date-err')?.textContent).toBe('Bitiş günü geçersiz.'))
  })

  it('sonucu bilinmeyen istek: pencere kapanır, liste yeniden okunur (körlemesine tekrar yok)', async () => {
    api.pqc.exceptionCreate.mockRejectedValue(new TypeError('Failed to fetch'))
    const { onClose, onSaved } = renderDialog()
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'gerekçe' } })
    fireEvent.change(slot('pqx-owner'), { target: { value: '11' } })
    fireEvent.change(slot('pqx-end'), { target: { value: '2027-03-01' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(onSaved).toHaveBeenCalled()
    expect(api.pqc.exceptionCreate).toHaveBeenCalledTimes(1)
  })
})

describe('sorumlu listesi', () => {
  it('liste okunamazsa hata + yeniden dene; ikinci okuma listeyi getirir', async () => {
    api.teams.members.mockResolvedValueOnce({ success: false, status: 503 }).mockResolvedValueOnce(MEMBERS)
    renderDialog()
    await waitFor(() => expect(slot('pqx-owner-retry')).not.toBeNull())
    fireEvent.click(slot('pqx-owner-retry'))
    await ownersReady()
    expect(slot('pqx-owner-retry')).toBeNull()
    expect(api.teams.members).toHaveBeenCalledTimes(2)
  })

  it('kayıtlı sorumlu artık etkin üye değilse seçimde "etkin değil" olarak kalır', async () => {
    renderDialog({ target: { item: { ...STORED, owner_user_id: 77, owner_name: 'Eski Sorumlu', owner_active: false } } })
    await ownersReady()
    const kept = [...slot('pqx-owner').querySelectorAll('option')].find((o) => o.value === '77')
    expect(kept).toBeTruthy()
    expect(kept.textContent).toContain('Eski Sorumlu')
    expect(slot('pqx-owner').value).toBe('77')
  })

  it('silinmiş sorumlu da adıyla seçimde kalır', async () => {
    renderDialog({ target: { item: { ...STORED, owner_user_id: 78, owner_name: 'Silinen Kişi', owner_deleted: true } } })
    await ownersReady()
    const kept = [...slot('pqx-owner').querySelectorAll('option')].find((o) => o.value === '78')
    expect(kept.textContent).toContain('Silinen Kişi')
  })
})

describe('mevcut risk kabulünü düzenleme', () => {
  it('değişiklik yoksa istek gitmez ve pencere kapanır', async () => {
    const { onClose } = renderDialog({ target: { item: STORED } })
    expect(slot('pqx-dialog').getAttribute('data-mode')).toBe('edit')
    await ownersReady()
    fireEvent.click(slot('pqx-save'))
    expect(onClose).toHaveBeenCalled()
    expect(api.pqc.exceptionSave).not.toHaveBeenCalled()
  })

  it('yalnız değişen alan + okunan sürüm gönderilir', async () => {
    api.pqc.exceptionSave.mockResolvedValue({ success: true, data: { ...STORED, version: 4 } })
    const { onClose } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.change(slot('pqx-end'), { target: { value: '2027-09-30' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(api.pqc.exceptionSave).toHaveBeenCalledWith(41, { end_date: '2027-09-30', version: 3 })
  })

  it('eşzamanlı değişiklik: bant kimi gösterir, kaydet kapanır, "son hâli yükle" formu yeniler', async () => {
    api.pqc.exceptionSave.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', updated_by: 'Mehmet Demir', updated_at: '2026-12-31T09:00:00Z' })
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [{ ...STORED, reason: 'Başkasının yazdığı gerekçe', version: 4 }] } })
    renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'Benim gerekçem' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(slot('pqx-conflict')).not.toBeNull())
    expect(slot('pqx-conflict').textContent).toContain('Mehmet Demir')
    expect(slot('pqx-save').disabled).toBe(true)

    fireEvent.click(within(slot('pqx-conflict')).getByRole('button'))
    await waitFor(() => expect(slot('pqx-conflict')).toBeNull())
    expect(slot('pqx-reason').value).toBe('Başkasının yazdığı gerekçe')
    expect(slot('pqx-save').disabled).toBe(false)
  })

  it('son hâli yüklerken kayıt silinmişse pencere kapanır', async () => {
    api.pqc.exceptionSave.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [], truncated: false } })
    const { onClose, onSaved } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'Benim gerekçem' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(slot('pqx-conflict')).not.toBeNull())
    fireEvent.click(within(slot('pqx-conflict')).getByRole('button'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(onSaved).toHaveBeenCalled()
  })

  it('son hâli okunamazsa bant kalır', async () => {
    api.pqc.exceptionSave.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    api.pqc.exceptions.mockResolvedValue({ success: true, data: { items: [], truncated: true } })
    const { onClose } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'Benim gerekçem' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(slot('pqx-conflict')).not.toBeNull())
    fireEvent.click(within(slot('pqx-conflict')).getByRole('button'))
    await waitFor(() => expect(api.pqc.exceptions).toHaveBeenCalled())
    await waitFor(() => expect(within(slot('pqx-conflict')).getByRole('button').disabled).toBe(false))
    expect(slot('pqx-conflict')).not.toBeNull()
    expect(onClose).not.toHaveBeenCalled()
  })

  it('takım değiştiyse kayıt yapılmaz, pencere kapanır', async () => {
    api.pqc.exceptionSave.mockResolvedValue({ success: false, status: 409, code: 'PQC_EXCEPTION_TEAM_CHANGED', error: 'Kayıt başka takıma geçti.' })
    const { onClose, onSaved } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'Benim gerekçem' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(onSaved).toHaveBeenCalled()
  })

  it('başka bir hata: pencere açık kalır', async () => {
    api.pqc.exceptionSave.mockResolvedValue({ success: false, status: 403, code: 'FORBIDDEN', error: 'Yetkiniz yok.' })
    const { onClose } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.change(slot('pqx-reason'), { target: { value: 'Benim gerekçem' } })
    fireEvent.click(slot('pqx-save'))
    await waitFor(() => expect(slot('pqx-save').disabled).toBe(false))
    await waitFor(() => expect(api.pqc.exceptionSave).toHaveBeenCalled())
    expect(onClose).not.toHaveBeenCalled()
  })
})

describe('risk kabulünü kaldırma', () => {
  it('onaydan sonra okunan sürümle silinir', async () => {
    api.pqc.exceptionDelete.mockResolvedValue({ success: true })
    const { onClose, onSaved } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.click(slot('pqx-delete'))
    const dlg = await confirmDialog()
    fireEvent.click(within(dlg).getByRole('button', { name: 'Remove' }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(api.pqc.exceptionDelete).toHaveBeenCalledWith(41, 3)
    expect(onSaved).toHaveBeenCalled()
  })

  it('vazgeçilirse silme isteği gitmez', async () => {
    renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.click(slot('pqx-delete'))
    const dlg = await confirmDialog()
    const cancel = within(dlg).getAllByRole('button').find((b) => b.textContent !== 'Remove')
    fireEvent.click(cancel)
    await waitFor(() => expect(slot('alert-dialog-content')).toBeNull())
    expect(api.pqc.exceptionDelete).not.toHaveBeenCalled()
  })

  it('silmede eşzamanlı değişiklik bandı gösterilir', async () => {
    api.pqc.exceptionDelete.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', updated_by: 'Mehmet Demir' })
    const { onClose } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.click(slot('pqx-delete'))
    const dlg = await confirmDialog()
    fireEvent.click(within(dlg).getByRole('button', { name: 'Remove' }))
    await waitFor(() => expect(slot('pqx-conflict')).not.toBeNull())
    expect(onClose).not.toHaveBeenCalled()
  })

  it('silmenin sonucu bilinmiyorsa pencere kapanır, liste yeniden okunur', async () => {
    api.pqc.exceptionDelete.mockResolvedValue({ success: false, status: 504 })
    const { onClose, onSaved } = renderDialog({ target: { item: STORED } })
    await ownersReady()
    fireEvent.click(slot('pqx-delete'))
    const dlg = await confirmDialog()
    fireEvent.click(within(dlg).getByRole('button', { name: 'Remove' }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(onSaved).toHaveBeenCalled()
  })

  it('düzenleme yetkisi yoksa kaldır düğmesi çizilmez', async () => {
    renderDialog({ target: { item: { ...STORED, can_edit: false } } })
    await ownersReady()
    expect(slot('pqx-delete')).toBeNull()
  })
})
