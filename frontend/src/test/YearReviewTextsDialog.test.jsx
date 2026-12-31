import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Yıl özeti metin penceresi (YearReviewTextsDialog, 2026-12-31). Pinlenenler:
 *  - açılışta seçili dilin metinleri okunur; yalnız DEĞİŞEN alanlar + `version` gönderilir;
 *  - değişiklik yoksa istek gitmez, pencere kapanır;
 *  - 409 CONCURRENT_MODIFICATION → kim / ne zaman bandı (yazılan ezilmez);
 *  - sunucu alan hatası alanın altında; istemci sınırı aşılınca istek gitmez;
 *  - okunamayan metin "okunamadı" + yeniden dene, eski sunucu "bu sürümde yok".
 * Fixture'lar sahte (`e2e/support/yearReviewMocks.js`).
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    yearReview: { texts: vi.fn(), saveTexts: vi.fn() },
  }),
}))

import { api } from '../api/client'
import YearReviewTextsDialog from '../components/yearreview/YearReviewTextsDialog.jsx'
import { EN } from '../i18n/en.js'
import { yrTexts } from '../../e2e/support/yearReviewMocks.js'
import { TEXT_LIMITS } from '../components/yearreview/yearReviewModel.js'

const tEN = (k, ...a) => String(EN[k] ?? k).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const ok = (data) => ({ success: true, data })
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)

function setup(props = {}) {
  const onClose = vi.fn()
  const onSaved = vi.fn()
  render(<YearReviewTextsDialog open year={2026} initialLang="tr" onClose={onClose} onSaved={onSaved} {...props} />)
  return { onClose, onSaved }
}

beforeEach(() => {
  vi.clearAllMocks()
  api.yearReview.texts.mockReset()
  api.yearReview.saveTexts.mockReset()
  api.yearReview.texts.mockResolvedValue(ok(yrTexts({ version: 3 })))
})

describe('YearReviewTextsDialog', () => {
  it('yalnız değişen alan + version gönderilir; kaydedilince bildirilir ve kapanır', async () => {
    api.yearReview.saveTexts.mockImplementation(async (_y, _l, body) => ok(yrTexts({ ...body, version: 4 })))
    const { onClose, onSaved } = setup()
    await waitFor(() => expect(slot('yr-texts-intro')).toBeTruthy())
    expect(api.yearReview.texts).toHaveBeenCalledWith(2026, 'tr', expect.anything())
    fireEvent.change(slot('yr-texts-intro'), { target: { value: 'Yeni giriş metni.' } })
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(api.yearReview.saveTexts).toHaveBeenCalledTimes(1))
    expect(api.yearReview.saveTexts).toHaveBeenCalledWith(2026, 'tr', { version: 3, intro: 'Yeni giriş metni.' })
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(onSaved).toHaveBeenCalledWith(expect.objectContaining({ intro: 'Yeni giriş metni.' }), 'tr')
  })

  it('değişiklik yoksa istek gitmez, pencere kapanır', async () => {
    const { onClose } = setup()
    await waitFor(() => expect(slot('yr-texts-save')).toBeTruthy())
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
    expect(api.yearReview.saveTexts).not.toHaveBeenCalled()
  })

  it('409 CONCURRENT_MODIFICATION → kim / ne zaman bandı; yazılan metin kalır, pencere açık', async () => {
    api.yearReview.saveTexts.mockResolvedValue({
      success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x',
      updated_by_name: 'Sahte Yönetici', updated_at: '2026-12-31T08:00:00Z',
    })
    const { onClose } = setup()
    await waitFor(() => expect(slot('yr-texts-thanks')).toBeTruthy())
    fireEvent.change(slot('yr-texts-thanks'), { target: { value: 'Benim teşekkürüm.' } })
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(slot('yr-texts-conflict')).toBeTruthy())
    expect(slot('yr-texts-conflict').textContent).toContain('Sahte Yönetici')
    expect(slot('yr-texts-thanks').value).toBe('Benim teşekkürüm.')
    expect(onClose).not.toHaveBeenCalled()
  })

  it('409 → "Son hâli yükle": yazılan alan korunur, diğerleri güncel değeri alır, kayıt YENİ sürümü gönderir', async () => {
    api.yearReview.saveTexts
      .mockResolvedValueOnce({
        success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x',
        updated_by_name: 'Sahte Yönetici', updated_at: '2026-12-31T08:00:00Z',
      })
      .mockImplementationOnce(async (_y, _l, body) => ok(yrTexts({ ...body, version: 6 })))
    const { onClose } = setup()
    await waitFor(() => expect(slot('yr-texts-thanks')).toBeTruthy())
    fireEvent.change(slot('yr-texts-thanks'), { target: { value: 'Benim teşekkürüm.' } })
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(slot('yr-texts-conflict')).toBeTruthy())
    // Arada başkası girişi değiştirmiş (sürüm 5).
    api.yearReview.texts.mockResolvedValueOnce(ok(yrTexts({ version: 5, intro: 'Başkasının girişi.' })))
    fireEvent.click(slot('yr-texts-load-latest'))
    await waitFor(() => expect(slot('yr-texts-rebased')).toBeTruthy())
    expect(slot('yr-texts-thanks').value).toBe('Benim teşekkürüm.')
    expect(slot('yr-texts-intro').value).toBe('Başkasının girişi.')
    expect(slot('yr-texts-rebased').getAttribute('data-kept')).toBe('thanks')
    expect(slot('yr-texts-rebased').textContent).toContain(tEN('yr.texts.field.thanks'))
    expect(slot('yr-texts-conflict')).toBeNull()
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(api.yearReview.saveTexts).toHaveBeenCalledTimes(2))
    expect(api.yearReview.saveTexts).toHaveBeenLastCalledWith(2026, 'tr', { version: 5, thanks: 'Benim teşekkürüm.' })
    await waitFor(() => expect(onClose).toHaveBeenCalled())
  })

  it('sonucu bilinmeyen kayıt → "Son hâli yükle": kayıt sunucuya ulaşmışsa "kaydedilmiş görünüyor", istek gitmez', async () => {
    api.yearReview.saveTexts.mockResolvedValueOnce({ success: false, status: 0, code: 'REQUEST_TIMEOUT', error: '' })
    setup()
    await waitFor(() => expect(slot('yr-texts-invite')).toBeTruthy())
    fireEvent.change(slot('yr-texts-invite'), { target: { value: 'Yeni davet.' } })
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(slot('yr-texts-unsure')).toBeTruthy())
    api.yearReview.texts.mockResolvedValueOnce(ok(yrTexts({ version: 4, invite: 'Yeni davet.' })))
    fireEvent.click(slot('yr-texts-load-latest'))
    await waitFor(() => expect(slot('yr-texts-rebased')).toBeTruthy())
    expect(slot('yr-texts-rebased').textContent).toContain(tEN('yr.texts.rebasedSaved'))
    expect(slot('yr-texts-invite').value).toBe('Yeni davet.')
  })

  it('"Son hâli yükle" okunamazsa yazılan metin olduğu gibi kalır', async () => {
    api.yearReview.saveTexts.mockResolvedValueOnce({
      success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x',
    })
    setup()
    await waitFor(() => expect(slot('yr-texts-thanks')).toBeTruthy())
    fireEvent.change(slot('yr-texts-thanks'), { target: { value: 'Benim teşekkürüm.' } })
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(slot('yr-texts-conflict')).toBeTruthy())
    api.yearReview.texts.mockResolvedValueOnce({ success: false, status: 500, code: 'X', error: 'okunamadı' })
    fireEvent.click(slot('yr-texts-load-latest'))
    await waitFor(() => expect(api.yearReview.texts).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(slot('yr-texts-load-latest').disabled).toBe(false))
    expect(slot('yr-texts-thanks').value).toBe('Benim teşekkürüm.')
    expect(slot('yr-texts-conflict')).toBeTruthy()
  })

  it('sunucu alan hatası alanın altında gösterilir', async () => {
    api.yearReview.saveTexts.mockResolvedValue({
      success: false, status: 400, code: 'VALIDATION_FAILED', error: 'x',
      fields: { invite: 'Davet metni çok uzun (sunucu).' }, field: 'invite',
    })
    setup()
    await waitFor(() => expect(slot('yr-texts-invite')).toBeTruthy())
    fireEvent.change(slot('yr-texts-invite'), { target: { value: 'Değişen davet.' } })
    fireEvent.click(slot('yr-texts-save'))
    expect(await screen.findByText('Davet metni çok uzun (sunucu).')).toBeTruthy()
    expect(slot('yr-texts-invite').getAttribute('aria-invalid')).toBe('true')
  })

  it('istemci sınırı aşılınca istek gitmez, hata alanın altında', async () => {
    setup()
    await waitFor(() => expect(slot('yr-texts-intro')).toBeTruthy())
    fireEvent.change(slot('yr-texts-intro'), { target: { value: 'a'.repeat(TEXT_LIMITS.intro + 1) } })
    fireEvent.click(slot('yr-texts-save'))
    await waitFor(() => expect(slot('yr-texts-intro').getAttribute('aria-invalid')).toBe('true'))
    expect(api.yearReview.saveTexts).not.toHaveBeenCalled()
  })

  it('okunamayan metin "okunamadı" + yeniden dene; eski sunucu "bu sürümde yok"', async () => {
    api.yearReview.texts.mockResolvedValueOnce({ success: false, status: 500, code: 'X', error: '' })
    setup()
    expect(await screen.findByText(tEN('yr.texts.readProblem'))).toBeTruthy()
    expect(slot('yr-texts-intro')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: tEN('yr.retry') }))
    await waitFor(() => expect(slot('yr-texts-intro')).toBeTruthy())
    expect(api.yearReview.texts).toHaveBeenCalledTimes(2)
  })

  it('405 → bu sürümde yok', async () => {
    api.yearReview.texts.mockResolvedValue({ success: false, status: 405, error: '' })
    setup()
    expect(await screen.findByText(tEN('yr.unsupported'))).toBeTruthy()
    expect(slot('yr-texts-save')).toBeNull()
  })
})
