import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: { purgeRoutine: vi.fn(), restoreRoutine: vi.fn(), startFresh: vi.fn() },
    admin: { oncallRoutines: { deleted: vi.fn() } },
  }),
}))

import { api } from '../api/client'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import RoutineDeletedBanner from '../components/oncallroutine/RoutineDeletedBanner.jsx'
import PurgeRoutineDialog from '../components/oncallroutine/PurgeRoutineDialog.jsx'
import OnCallRoutineDeletedList from '../components/admin/OnCallRoutineDeletedList.jsx'
import { PURGE_ITEMS, purgeNameMatches } from '../components/oncallroutine/routinePurgeModel.js'

/**
 * Nöbet rutini KALICI silme (2026-12-12) — ön yüz.
 *  - Ad kuralı sunucunun eşi: baş / son boşluk + Türkçe katlama (İ / ı), boş ad asla eşleşmez, aksan katlanmaz.
 *  - "Kalıcı olarak sil" yalnız yetkili (can_restore) yöneticiye; onay düğmesi ad eşleşene dek kapalı.
 *  - Sonucu belirsiz istek "silindi" denmez: "sonuç bilinmiyor" + yeniden okuma, körlemesine yeniden deneme yok.
 */
const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const $ = (slot, root = document) => root.querySelector(`[data-slot="${slot}"]`)
const $$ = (slot, root = document) => [...root.querySelectorAll(`[data-slot="${slot}"]`)]
/** Gerçek uzunlukta takım adı — kırpılmadan sarmalı. */
const TEAM = 'İnternet Şubesi ve Altyapı Operasyon Ekibi (Merkez — Gece Vardiyası)'
const DELETED = { at: '2026-12-01T07:30:00Z', by_name: 'Mehmet Can Öztürk', can_restore: true }

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
})

describe('ad kuralı (sunucu eşi)', () => {
  it('baş / son boşluk ve Türkçe büyük / küçük harf önemsiz; boş, eksik, başka ad ve aksan farkı reddedilir', () => {
    expect(purgeNameMatches('  ÖDEME SİSTEMLERİ ', 'Ödeme Sistemleri')).toBe(true)
    expect(purgeNameMatches('istanbul', 'İSTANBUL')).toBe(true)
    expect(purgeNameMatches('ırmak', 'IRMAK')).toBe(true)
    expect(purgeNameMatches('Ödeme', 'Ödeme Sistemleri')).toBe(false)
    expect(purgeNameMatches('', '')).toBe(false)
    expect(purgeNameMatches('   ', '   ')).toBe(false)
    expect(purgeNameMatches(null, 'Ödeme')).toBe(false)
    expect(purgeNameMatches('42', 42)).toBe(false)
    expect(purgeNameMatches('Odeme Sistemleri', 'Ödeme Sistemleri')).toBe(false)
  })
})

describe('onay penceresi', () => {
  const mount = (props = {}) => render(
    <PurgeRoutineDialog teamId={10} teamName={TEAM} onClose={vi.fn()} onPurged={vi.fn()} onUnsure={vi.fn()} {...props} />)
  const type = (v) => fireEvent.change($('or-purge-name'), { target: { value: v } })

  it('neyin silineceğini listeler, geri alınamaz der, takım adını tam gösterir (sarar)', () => {
    mount()
    expect($('or-purge-body').textContent).toBe(tr('or.purge.body', TEAM))
    expect($('or-purge-irreversible').textContent).toBe(TR['or.purge.irreversible'])
    expect($$('or-purge-list')[0].querySelectorAll('li')).toHaveLength(PURGE_ITEMS.length)
    expect($('or-purge-team').textContent).toBe(TEAM)
    expect($('or-purge-body').className).toContain('[overflow-wrap:anywhere]')
    expect($('or-purge-keeps').textContent).toBe(TR['or.purge.keeps'])
  })

  it('onay düğmesi ad eşleşene dek kapalı; eksik / yanlış ad isteği göndermez', () => {
    mount()
    expect($('or-purge-confirm')).toBeDisabled()
    type('İnternet Şubesi')
    expect($('or-purge-confirm')).toBeDisabled()
    fireEvent.click($('or-purge-confirm'))
    expect(api.oncallRoutines.purgeRoutine).not.toHaveBeenCalled()
    type(`  ${TEAM.toLocaleUpperCase('tr-TR')} `)
    expect($('or-purge-confirm')).not.toBeDisabled()
    expect($('or-purge-confirm').dataset.ready).toBe('true')
  })

  it('başarı: yazılan ad gönderilir, bildirim, onPurged', async () => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: true, data: { purged: true, deleted: false } })
    const onPurged = vi.fn()
    mount({ onPurged })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onPurged).toHaveBeenCalledTimes(1))
    expect(api.oncallRoutines.purgeRoutine).toHaveBeenCalledWith(10, TEAM)
    expect(await screen.findByText(tr('or.purge.done', TEAM))).toBeInTheDocument()
  })

  it('iki kez hızlı tıklama / Enter tek istek gönderir; beklerken alan ve düğmeler kapalı', async () => {
    let release
    api.oncallRoutines.purgeRoutine.mockImplementation(() => new Promise((r) => { release = r }))
    const onPurged = vi.fn()
    mount({ onPurged })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    fireEvent.submit($('or-purge-name').closest('form'))
    expect(api.oncallRoutines.purgeRoutine).toHaveBeenCalledTimes(1)
    expect($('or-purge-confirm')).toBeDisabled()
    expect($('or-purge-cancel')).toBeDisabled()
    expect($('or-purge-confirm').textContent).toContain(TR['or.purge.purging'])
    release({ success: true, data: { purged: true } })
    await waitFor(() => expect(onPurged).toHaveBeenCalledTimes(1))
  })

  it.each([
    ['ağ hatası', { success: false, status: 0, code: 'NETWORK_ERROR' }],
    ['zaman aşımı', { success: false, status: 0, code: 'REQUEST_TIMEOUT' }],
    ['ağ geçidi', { success: false, status: 504 }],
  ])('sonucu belirsiz (%s) → "silindi" denmez; sonuç bilinmiyor + yeniden oku', async (_, res) => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue(res)
    const onPurged = vi.fn()
    const onUnsure = vi.fn()
    mount({ onPurged, onUnsure })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onUnsure).toHaveBeenCalledTimes(1))
    expect(onPurged).not.toHaveBeenCalled()
    expect(await screen.findByText(TR['or.purge.unsure'])).toBeInTheDocument()
    expect(screen.queryByText(tr('or.purge.done', TEAM))).toBeNull()
    expect(api.oncallRoutines.purgeRoutine).toHaveBeenCalledTimes(1)
  })

  it('istisna fırlatan istek de belirsizdir', async () => {
    api.oncallRoutines.purgeRoutine.mockRejectedValue(new Error('Failed to fetch'))
    const onUnsure = vi.fn()
    mount({ onUnsure })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onUnsure).toHaveBeenCalledTimes(1))
    expect(screen.queryByText('Failed to fetch')).toBeNull()
  })

  it('sunucu ad reddi (400 confirm_name) → metin alanın altında, alan geçersiz işaretli; yazınca kalkar', async () => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({
      success: false, status: 400, code: 'VALIDATION_FAILED', field: 'confirm_name', error: 'Yazdığınız ad eşleşmiyor (sunucu).',
    })
    const onPurged = vi.fn()
    mount({ onPurged })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect($('or-purge-error')).not.toBeNull())
    expect($('or-purge-error').textContent).toBe('Yazdığınız ad eşleşmiyor (sunucu).')
    expect($('or-purge-name').getAttribute('aria-invalid')).toBe('true')
    expect($('or-purge-name').getAttribute('aria-describedby')).toBe($('or-purge-error').id)
    expect(onPurged).not.toHaveBeenCalled()
    type(`${TEAM} `)
    expect($('or-purge-error')).toBeNull()
  })

  it('rutin artık silinmiş değil (409 ROUTINE_NOT_DELETED) → bilgi + yeniden oku', async () => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: false, status: 409, code: 'ROUTINE_NOT_DELETED' })
    const onUnsure = vi.fn()
    mount({ onUnsure })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onUnsure).toHaveBeenCalledTimes(1))
    expect(await screen.findByText(TR['or.purge.notDeleted'])).toBeInTheDocument()
  })

  it('zaten kalıcı silinmiş (409 ROUTINE_NOT_CONFIGURED) → bilgi + onPurged', async () => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: false, status: 409, code: 'ROUTINE_NOT_CONFIGURED' })
    const onPurged = vi.fn()
    mount({ onPurged })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onPurged).toHaveBeenCalledTimes(1))
    expect(await screen.findByText(TR['or.purge.alreadyGone'])).toBeInTheDocument()
  })

  it.each([405, 404])('eski sunucu (%s) → "bu sürümde yok", pencere kapanır', async (status) => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: false, status, code: 'NOT_FOUND' })
    const onClose = vi.fn()
    mount({ onClose })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(await screen.findByText(TR['or.purge.unsupported'])).toBeInTheDocument()
  })

  it('yetki hatası (403) → sunucunun metni, pencere açık kalır', async () => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: false, status: 403, code: 'FORBIDDEN', error: 'Yetkiniz yok.' })
    const onClose = vi.fn()
    mount({ onClose })
    type(TEAM)
    fireEvent.click($('or-purge-confirm'))
    expect(await screen.findByText('Yetkiniz yok.')).toBeInTheDocument()
    expect(onClose).not.toHaveBeenCalled()
    expect($('or-purge-dialog')).not.toBeNull()
  })

  it('vazgeç → onClose, istek yok', () => {
    const onClose = vi.fn()
    mount({ onClose })
    fireEvent.click($('or-purge-cancel'))
    expect(onClose).toHaveBeenCalled()
    expect(api.oncallRoutines.purgeRoutine).not.toHaveBeenCalled()
  })
})

describe('silinmiş rutin bandı → kalıcı sil', () => {
  it('yönetici "Kalıcı olarak sil" ile pencereyi açar; başarıdan sonra sayfa yeniden okunur', async () => {
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: true, data: { purged: true } })
    const onChanged = vi.fn()
    render(<RoutineDeletedBanner teamId={10} teamName={TEAM} deleted={DELETED} onChanged={onChanged} />)
    expect($('or-purge-dialog')).toBeNull()
    fireEvent.click($('or-deleted-purge'))
    await waitFor(() => expect($('or-purge-dialog')).not.toBeNull())
    expect($('or-deleted-purge')).toBeDisabled()
    fireEvent.change($('or-purge-name'), { target: { value: TEAM } })
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))
    await waitFor(() => expect($('or-purge-dialog')).toBeNull())
  })

  it('üye (can_restore yok) kalıcı silme düğmesini görmez', () => {
    render(<RoutineDeletedBanner teamId={10} teamName={TEAM} deleted={{ ...DELETED, can_restore: false }} onChanged={vi.fn()} />)
    expect($('or-deleted-purge')).toBeNull()
  })
})

describe('Silinen rutinler listesi → kalıcı sil', () => {
  const ROWS = [
    { team_id: 7, team_name: TEAM, deleted_at: '2026-12-01T07:30:00Z', deleted_by_name: 'Mehmet Can Öztürk', tasks_active: 9,
      template_version: 4, module_visible: true, can_restore: true },
    { team_id: 8, team_name: 'Dijital Kanallar', deleted_at: '2026-11-28T06:00:00Z', deleted_by_name: null, tasks_active: 1,
      template_version: 2, module_visible: true, can_restore: false },
  ]

  it('düğme yalnız can_restore satırında; kalıcı silinince liste yeniden okunur, üst bileşen haberdar', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValueOnce({ success: true, data: ROWS })
      .mockResolvedValueOnce({ success: true, data: [ROWS[1]] })
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: true, data: { purged: true } })
    const onRestored = vi.fn()
    render(<OnCallRoutineDeletedList onRestored={onRestored} />)
    await waitFor(() => expect($$('ors-deleted-row')).toHaveLength(2))
    const [a, b] = $$('ors-deleted-row')
    expect($('ors-deleted-purge', b)).toBeNull()
    expect($('ors-deleted-purge', a).getAttribute('aria-label')).toBe(tr('or.adm.del.purgeAria', TEAM))
    fireEvent.click($('ors-deleted-purge', a))
    await waitFor(() => expect($('or-purge-dialog')).not.toBeNull())
    expect($('or-purge-team').textContent).toBe(TEAM)
    fireEvent.change($('or-purge-name'), { target: { value: TEAM.toLocaleLowerCase('tr-TR') } })
    fireEvent.click($('or-purge-confirm'))
    await waitFor(() => expect($$('ors-deleted-row')).toHaveLength(1))
    expect(api.oncallRoutines.purgeRoutine).toHaveBeenCalledWith(7, TEAM.toLocaleLowerCase('tr-TR'))
    expect(onRestored).toHaveBeenCalledTimes(1)
  })

  it('sonucu belirsiz → liste yeniden okunur, "silindi" denmez', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValue({ success: true, data: ROWS })
    api.oncallRoutines.purgeRoutine.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    const onRestored = vi.fn()
    render(<OnCallRoutineDeletedList onRestored={onRestored} />)
    await waitFor(() => expect($('ors-deleted-purge')).not.toBeNull())
    fireEvent.click($('ors-deleted-purge'))
    await waitFor(() => expect($('or-purge-dialog')).not.toBeNull())
    fireEvent.change($('or-purge-name'), { target: { value: TEAM } })
    fireEvent.click($('or-purge-confirm'))
    expect(await screen.findByText(TR['or.purge.unsure'])).toBeInTheDocument()
    await waitFor(() => expect(api.admin.oncallRoutines.deleted).toHaveBeenCalledTimes(2))
    expect(onRestored).not.toHaveBeenCalled()
  })
})
