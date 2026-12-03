import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, fireEvent, waitFor, within, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — "Kişiye bildir" penceresi (2026-12-02). Pinlenenler:
 *  - açılışta seçenekler okunur (görevin kimliğiyle); oturumdaki kişi üye listesinde çıkmaz; çipler tek tıkla ekler;
 *  - hazır mesaj kutuya yazılır; gönderim gövdesi kaynak türü + opak kimlikler + kırpılmış mesaj; sonuç alıcı başına
 *    (gönderildi / atlandı + neden; ham kod basılmaz);
 *  - seçenekler okunamazsa hata (asla "üye yok" denmez); eski sunucu (404) "bu sürümde yok";
 *  - takım dışı arama 300 ms sonra, en az 2 harf; sonuç "Takım dışı" rozeti taşır;
 *  - 429 uyarı tonunda, sunucu alan hatası (`user_ids`) seçim bölümünün altında; belirsiz sonuçta yeniden gönderilmez.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: { shareOptions: vi.fn(), shareSearch: vi.fn(), share: vi.fn() },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import NotifyDialog from '../components/oncallroutine/share/NotifyDialog.jsx'
import { ME, OTHER, THIRD, fail, ok } from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const $ = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const $$ = (s, root = document) => [...root.querySelectorAll(`[data-slot="${s}"]`)]

const MANAGER = { user_id: 'u-mgr', name: 'Can Öztürk (Dijital Kanallar / Uygulama Destek Müdürü)', role: 'LEADER', external: false }
const CONTACT = { user_id: 'u-db', name: 'Elif Arslan (Veritabanı Yönetimi / Kıdemli Veritabanı Uzmanı)', active: true, deleted: false, external: true }

function options(over = {}) {
  return {
    people: [{ ...ME, is_me: true }, { ...OTHER, is_me: false }, { ...THIRD, is_me: false }],
    oncall: { ...OTHER },
    managers: [MANAGER],
    contacts: [CONTACT],
    message_templates: ['Bakabilir misin?', 'Acil — lütfen hemen dönüş yap'],
    limits: { max_recipients: 20, message_max: 500 },
    sent_last_hour: 3,
    push_enabled: true,
    ...over,
  }
}

function renderDialog(props = {}) {
  const h = { onClose: vi.fn(), onSent: vi.fn() }
  const view = render(
    <NotifyDialog open teamId={12} source={{ kind: 'PROBLEM', problemId: 55 }} sourceLabel="Kuyruk birikiyor" taskId="t-dash" {...h} {...props} />,
  )
  return { ...view, ...h }
}
const loaded = () => waitFor(() => expect($('or-share-dialog')?.getAttribute('data-state')).toBe('ok'))
const memberBox = (name) => within($('or-share-members')).getByText(name).closest('label').querySelector('button[role="checkbox"]')

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  or().shareOptions.mockReset().mockResolvedValue(ok(options()))
  or().shareSearch.mockReset().mockResolvedValue(ok({ items: [], truncated: false }))
  or().share.mockReset()
})

describe('kişiye bildir penceresi', () => {
  it('seçenekler görevle okunur; kendisi listede yok; çip + işaret + hazır mesaj → gövde; sonuç alıcı başına', async () => {
    or().share.mockResolvedValue(ok({
      share_id: 7, source: 'PROBLEM', sent: 2, skipped: 1,
      recipients: [
        { user_id: OTHER.user_id, name: OTHER.name, external: false, skipped: null, mail: 'queued', push: 'queued' },
        { user_id: MANAGER.user_id, name: MANAGER.name, external: false, skipped: null, mail: 'queued', push: 'skipped', push_reason: 'OPTED_OUT' },
        { user_id: THIRD.user_id, name: THIRD.name, external: false, skipped: 'RECENTLY_NOTIFIED', mail: 'skipped', push: 'skipped' },
      ],
    }))
    const h = renderDialog()
    await loaded()
    expect(or().shareOptions).toHaveBeenCalledWith(12, expect.objectContaining({ taskId: 't-dash' }))
    expect(within($('or-share-members')).queryByText(ME.name)).toBeNull()
    expect($('or-share-source').textContent).toContain('Kuyruk birikiyor')
    // Çip: yöneticiler
    fireEvent.click($$('or-share-chip').find((b) => b.getAttribute('data-chip') === 'managers'))
    // İşaret: üçüncü kişi
    fireEvent.click(memberBox(THIRD.name))
    // Çip: nöbetçi
    fireEvent.click($$('or-share-chip').find((b) => b.getAttribute('data-chip') === 'oncall'))
    expect($('or-share-count').textContent).toBe('3/20')
    fireEvent.click($$('or-share-template')[0])
    expect($('or-share-message').value).toBe('Bakabilir misin?')
    await act(async () => { fireEvent.click($('or-share-send')) })
    expect(or().share).toHaveBeenCalledWith(12, {
      source: 'PROBLEM', problem_id: 55, user_ids: [MANAGER.user_id, THIRD.user_id, OTHER.user_id], message: 'Bakabilir misin?',
    })
    await waitFor(() => expect($('or-share-result')).not.toBeNull())
    expect($('or-share-result').getAttribute('data-sent')).toBe('2')
    const rows = $$('or-share-result-row')
    expect(rows).toHaveLength(3)
    expect(rows[1].textContent).toContain(TR['or.share.reason.OPTED_OUT'])
    expect(rows[2].textContent).toContain(TR['or.share.reason.RECENTLY_NOTIFIED'])
    expect(document.body.textContent).not.toContain('RECENTLY_NOTIFIED')
    expect(h.onSent).toHaveBeenCalledWith(expect.objectContaining({ share_id: 7 }))
    fireEvent.click($('or-share-done'))
    expect(h.onClose).toHaveBeenCalledTimes(1)
  })

  it('Ctrl+Enter gönderir; kimse seçili değilse gönderme düğmesi kapalı', async () => {
    or().share.mockResolvedValue(ok({ sent: 1, skipped: 0, recipients: [{ user_id: OTHER.user_id, name: OTHER.name, mail: 'queued', push: 'queued' }] }))
    renderDialog({ source: { kind: 'DAY_NOTE', day: '2026-11-26' }, taskId: null })
    await loaded()
    expect($('or-share-send').disabled).toBe(true)
    fireEvent.click(memberBox(OTHER.name))
    await act(async () => { fireEvent.keyDown($('or-share-message'), { key: 'Enter', ctrlKey: true }) })
    expect(or().share).toHaveBeenCalledWith(12, { source: 'DAY_NOTE', day: '2026-11-26', user_ids: [OTHER.user_id] })
  })

  it('seçenekler okunamazsa hata bandı — "üye yok" denmez; eski sunucu (404) "bu sürümde yok"', async () => {
    or().shareOptions.mockResolvedValueOnce(fail(500, 'INTERNAL'))
    const { unmount } = renderDialog()
    await waitFor(() => expect($('or-share-options-failed')).not.toBeNull())
    expect($('or-share-no-members')).toBeNull()
    expect($('or-share-send').disabled).toBe(true)
    unmount()
    or().shareOptions.mockResolvedValueOnce(fail(404, null))
    renderDialog()
    await waitFor(() => expect($('or-share-unsupported')).not.toBeNull())
    expect($('or-share-unsupported').textContent).toContain(TR['or.share.unsupported'])
  })

  it('takım dışı arama 300 ms sonra en az 2 harfle; sonuç "Takım dışı" rozetiyle seçilir', async () => {
    const ext = { user_id: 'u-ext', name: 'Burak Şahin (Ağ Güvenliği / Güvenlik Mühendisi)', team_name: 'Ağ Güvenliği' }
    or().shareSearch.mockResolvedValue(ok({ items: [ext], truncated: false }))
    renderDialog()
    await loaded()
    fireEvent.change($('or-share-search'), { target: { value: 'b' } })
    await new Promise((r) => setTimeout(r, 350))
    expect(or().shareSearch).not.toHaveBeenCalled()
    fireEvent.change($('or-share-search'), { target: { value: 'bur' } })
    await waitFor(() => expect($('or-share-search-results')).not.toBeNull())
    expect(or().shareSearch).toHaveBeenCalledTimes(1)
    expect(or().shareSearch.mock.calls[0].slice(0, 2)).toEqual([12, 'bur'])
    const hit = $('or-share-search-hit')
    expect($('or-share-external', hit)).not.toBeNull()
    fireEvent.click(hit)
    expect(hit.getAttribute('aria-pressed')).toBe('true')
    const sel = $('or-share-selected-person')
    expect(sel.textContent).toContain(ext.name)
    expect($('or-share-external', sel)).not.toBeNull()
  })

  it('429 uyarı tonunda kodla; sunucunun user_ids alan hatası seçim bölümünün altında', async () => {
    or().share.mockResolvedValueOnce(fail(429, 'RATE_LIMITED', { error: 'Bildirim sınırına ulaşıldı: kişi başına saatte en çok 30 bildirim.' }))
    renderDialog()
    await loaded()
    fireEvent.click(memberBox(OTHER.name))
    await act(async () => { fireEvent.click($('or-share-send')) })
    await waitFor(() => expect($('or-share-error')).not.toBeNull())
    expect($('or-share-error').getAttribute('data-code')).toBe('RATE_LIMITED')
    expect($('or-share-error').textContent).toContain('saatte en çok 30')

    or().share.mockResolvedValueOnce(fail(400, 'VALIDATION_FAILED', { field: 'user_ids', error: 'Kişi takımın etkin üyesi değil.' }))
    await act(async () => { fireEvent.click($('or-share-send')) })
    await waitFor(() => expect(within($('or-share-selected')).getByRole('alert').textContent).toContain('etkin üyesi değil'))
  })

  it('yanıt alınamazsa (ağ) "belirsiz" der ve kendiliğinden yeniden göndermez', async () => {
    or().share.mockRejectedValueOnce(Object.assign(new TypeError('Failed to fetch'), { errorInfo: { status: 0, code: 'NETWORK_ERROR' } }))
    renderDialog()
    await loaded()
    fireEvent.click(memberBox(OTHER.name))
    await act(async () => { fireEvent.click($('or-share-send')) })
    await waitFor(() => expect($('or-share-error')).not.toBeNull())
    expect($('or-share-error').textContent).toContain(TR['or.share.unsure'])
    expect(or().share).toHaveBeenCalledTimes(1)
  })
})
