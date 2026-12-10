import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — kişiye bildir parçaları (2026-12-02): sorun yanıtları (Z5), "Bana iletilenler" (Z3), sorumlu (Z4).
 * Pinlenenler:
 *  - yanıtlar kapalı başlar, açılınca okunur; okunamazsa hata + yeniden dene (asla "yanıt yok"); yazma kutusu yalnız
 *    `can_write` ile; kişi yalnız kendi yanıtını onayla siler; sayı kartla eşitlenir; boş / uzun yanıt gönderilmez;
 *  - iletilenler: görülmeyenler varsayılan; "Gördüm" / "Tümünü gördüm" işaretler ve rozeti hemen yeniler; "Aç" görüldü
 *    sayar; okunamazsa hata (asla "iletilen yok"); eski sunucu "bu sürümde yok";
 *  - sorumlu: alan yoksa (eski sunucu) satır yok; "Kendime ata" `@me` gönderir; 409 güncel hâli okutur ve söyler;
 *    çözülmüş sorunda değiştirilemez; silinmiş / pasif kişi rozetle.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      comments: vi.fn(), addComment: vi.fn(), deleteComment: vi.fn(), inbox: vi.fn(), markSeen: vi.fn(),
      shareOptions: vi.fn(), setProblemAssignee: vi.fn(),
    },
  }),
}))
vi.mock('../components/oncallroutine/useRoutineBadge.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, refreshRoutineBadge: vi.fn() }
})
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import ProblemComments from '../components/oncallroutine/share/ProblemComments.jsx'
import ShareInbox from '../components/oncallroutine/share/ShareInbox.jsx'
import ProblemAssignee, { ME as ASSIGN_ME } from '../components/oncallroutine/share/ProblemAssignee.jsx'
import { refreshRoutineBadge } from '../components/oncallroutine/useRoutineBadge.js'
import { ME, OTHER, THIRD, buildProblem, fail, ok } from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const $ = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const $$ = (s, root = document) => [...root.querySelectorAll(`[data-slot="${s}"]`)]
const pick = (opt) => { fireEvent.mouseDown(opt); fireEvent.click(opt) }
async function confirmTop() {
  const box = await waitFor(() => { const c = $('alert-dialog-content'); expect(c).not.toBeNull(); return c })
  fireEvent.click(within(box).getAllByRole('button').at(-1))
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  for (const fn of Object.values(or())) fn?.mockReset?.()
})

describe('sorun yanıtları', () => {
  const comment = (over = {}) => ({
    id: 1, problem_id: 55, body: 'Tüketiciyi yeniden başlattım.', author_id: OTHER.user_id, author_name: OTHER.name,
    created_at: '2026-11-26T07:42:00Z', can_delete: false, ...over,
  })

  it('kapalı başlar (sayı karttan); açılınca okunur; yazma + Ctrl+Enter; kendi yanıtını onayla siler; sayı eşitlenir', async () => {
    or().comments.mockResolvedValue(ok({ items: [comment(), comment({ id: 2, author_name: ME.name, can_delete: true, body: 'Bakıyorum' })], total: 2, max: 200, body_max: 2000, can_write: true }))
    or().addComment.mockResolvedValue(ok({ comment: comment({ id: 3, author_name: ME.name, can_delete: true, body: 'Düzeldi' }) }))
    or().deleteComment.mockResolvedValue(ok({ deleted: true }))
    const onCountChange = vi.fn()
    render(<ProblemComments problemId={55} count={2} onCountChange={onCountChange} />)
    expect($('or-problem-comments').getAttribute('data-open')).toBe('false')
    expect($('or-problem-comments-toggle').textContent).toContain('2')
    expect(or().comments).not.toHaveBeenCalled()
    fireEvent.click($('or-problem-comments-toggle'))
    await waitFor(() => expect($$('or-problem-comment')).toHaveLength(2))
    expect(or().comments).toHaveBeenCalledWith(55)
    // yalnız kendi yanıtında silme
    expect($('or-problem-comment-delete', $$('or-problem-comment')[0])).toBeNull()
    expect($('or-problem-comment-delete', $$('or-problem-comment')[1])).not.toBeNull()
    fireEvent.change($('or-problem-comment-input'), { target: { value: '  Düzeldi  ' } })
    await act(async () => { fireEvent.keyDown($('or-problem-comment-input'), { key: 'Enter', ctrlKey: true }) })
    expect(or().addComment).toHaveBeenCalledWith(55, { body: 'Düzeldi' })
    await waitFor(() => expect($$('or-problem-comment')).toHaveLength(3))
    expect($('or-problem-comment-input').value).toBe('')
    expect(onCountChange).toHaveBeenLastCalledWith(3)
    fireEvent.click($('or-problem-comment-delete', $$('or-problem-comment')[1]))
    await confirmTop()
    await waitFor(() => expect($$('or-problem-comment')).toHaveLength(2))
    expect(or().deleteComment).toHaveBeenCalledWith(55, 2)
    expect(onCountChange).toHaveBeenLastCalledWith(2)
  })

  it('boş yanıt gönderilmez; yazma yetkisi yoksa kutu yok; okunamazsa hata + yeniden dene', async () => {
    or().comments.mockResolvedValueOnce(fail(500, 'INTERNAL'))
    const { unmount } = render(<ProblemComments problemId={55} count={1} />)
    fireEvent.click($('or-problem-comments-toggle'))
    await waitFor(() => expect($('or-problem-comments-failed')).not.toBeNull())
    expect($('or-problem-comments-empty')).toBeNull()
    or().comments.mockResolvedValueOnce(ok({ items: [], total: 0, can_write: false }))
    await act(async () => { fireEvent.click($('or-problem-comments-retry')) })
    await waitFor(() => expect($('or-problem-comments-empty')).not.toBeNull())
    expect($('or-problem-comment-input')).toBeNull()
    unmount()

    or().comments.mockResolvedValueOnce(ok({ items: [], total: 0, can_write: true }))
    render(<ProblemComments problemId={55} count={0} />)
    fireEvent.click($('or-problem-comments-toggle'))
    await waitFor(() => expect($('or-problem-comment-input')).not.toBeNull())
    expect($('or-problem-comment-send').disabled).toBe(true)
    fireEvent.keyDown($('or-problem-comment-input'), { key: 'Enter', ctrlKey: true })
    expect(or().addComment).not.toHaveBeenCalled()
    expect(screen.getByRole('alert').textContent).toContain(TR['or.cmt.empty'])
  })

  it('eski sunucu (404): "bu sürümde yok"', async () => {
    or().comments.mockResolvedValueOnce(fail(404, null))
    render(<ProblemComments problemId={55} count={null} />)
    fireEvent.click($('or-problem-comments-toggle'))
    await waitFor(() => expect($('or-problem-comments-old')).not.toBeNull())
  })
})

describe('bana iletilenler', () => {
  const item = (over = {}) => ({
    id: 101, kind: 'SHARE', source: 'PROBLEM', team_id: 12, team_name: 'Dijital Kanallar SY', problem_id: 55, task_id: 't-dash',
    day: '2026-11-26', title: 'Ödeme kuyruğunda 1.240 mesaj bekliyor', severity: 'HIGH', excerpt: 'Tüketici yeniden başlatıldı.',
    message: 'Bakabilir misin?', sender_name: OTHER.name, external: false, seen_at: null, created_at: '2026-11-26T07:42:00Z',
    can_open: true, ...over,
  })

  it('görülmeyenler varsayılan; "Gördüm" satırı düşürür ve rozeti yeniler; "Aç" görüldü sayar ve gider', async () => {
    or().inbox.mockResolvedValue(ok({ items: [item(), item({ id: 102, kind: 'ASSIGN', message: null })], truncated: false, unseen: 2, window_days: 30 }))
    or().markSeen.mockResolvedValue(ok({ seen: 1, unseen: 1 }))
    const onOpenItem = vi.fn()
    render(<ShareInbox open onClose={() => {}} onOpenItem={onOpenItem} />)
    await waitFor(() => expect($$('or-inbox-item')).toHaveLength(2))
    expect(or().inbox).toHaveBeenCalledWith({ status: 'unseen' })
    expect($$('or-inbox-item')[0].textContent).toContain('Bakabilir misin?')
    expect($$('or-inbox-item')[1].textContent).toContain(TR['or.inbox.kindAssign'])
    await act(async () => { fireEvent.click($('or-inbox-seen', $$('or-inbox-item')[1])) })
    expect(or().markSeen).toHaveBeenCalledWith({ ids: [102] })
    await waitFor(() => expect($$('or-inbox-item')).toHaveLength(1))
    expect(refreshRoutineBadge).toHaveBeenCalledWith({ immediate: true })
    await act(async () => { fireEvent.click($('or-inbox-open')) })
    expect(onOpenItem).toHaveBeenCalledWith(expect.objectContaining({ id: 101, problem_id: 55 }))
    expect(or().markSeen).toHaveBeenLastCalledWith({ ids: [101] })
  })

  it('"Tümü" görülenleri de gösterir; "Tümünü gördüm" görülmeyenlerin hepsini tek istekte işaretler', async () => {
    or().inbox.mockImplementation(async ({ status } = {}) => ok({
      items: status === 'unseen' ? [item()] : [item(), item({ id: 103, seen_at: '2026-11-26T08:00:00Z' }), item({ id: 104 })],
      truncated: false, window_days: 30,
    }))
    or().markSeen.mockResolvedValue(ok({ seen: 2, unseen: 0 }))
    render(<ShareInbox open onClose={() => {}} />)
    await waitFor(() => expect($$('or-inbox-item')).toHaveLength(1))
    fireEvent.click(screen.getByRole('button', { name: TR['or.inbox.all'] }))
    await waitFor(() => expect($$('or-inbox-item')).toHaveLength(3))
    expect($$('or-inbox-item')[1].getAttribute('data-seen')).toBe('true')
    await act(async () => { fireEvent.click($('or-inbox-seen-all')) })
    expect(or().markSeen).toHaveBeenCalledWith({ ids: [101, 104] })
    await waitFor(() => expect($$('or-inbox-item').every((el) => el.getAttribute('data-seen') === 'true')).toBe(true))
  })

  it('süzgeç değişince önceki süzgecin satırları kalmaz; okuma başarısızsa eski liste yeni süzgecin altında görünmez (2026-12-10)', async () => {
    or().inbox
      .mockResolvedValueOnce(ok({ items: [item(), item({ id: 103, seen_at: '2026-11-26T08:00:00Z' })], truncated: false, window_days: 30 }))
    render(<ShareInbox open onClose={() => {}} />)
    await waitFor(() => expect($$('or-inbox-item')).toHaveLength(2))
    fireEvent.click(screen.getByRole('button', { name: TR['or.inbox.all'] }))
    or().inbox.mockResolvedValueOnce(fail(500, 'INTERNAL'))
    fireEvent.click(screen.getByRole('button', { name: TR['or.inbox.unseen'] }))
    await waitFor(() => expect($('or-inbox-failed')).not.toBeNull())
    expect($$('or-inbox-item')).toHaveLength(0)
  })

  it('okunamazsa hata (asla "iletilen yok"); eski sunucu "bu sürümde yok"; Aç yalnız can_open ile', async () => {
    or().inbox.mockResolvedValueOnce(fail(500, 'INTERNAL'))
    const { unmount } = render(<ShareInbox open onClose={() => {}} />)
    await waitFor(() => expect($('or-inbox-failed')).not.toBeNull())
    expect($('or-inbox-empty')).toBeNull()
    unmount()
    or().inbox.mockResolvedValueOnce(fail(405, null))
    const second = render(<ShareInbox open onClose={() => {}} />)
    await waitFor(() => expect($('or-inbox-old')).not.toBeNull())
    second.unmount()
    or().inbox.mockResolvedValueOnce(ok({ items: [item({ can_open: false })], truncated: true, window_days: 30 }))
    render(<ShareInbox open onClose={() => {}} />)
    await waitFor(() => expect($$('or-inbox-item')).toHaveLength(1))
    expect($('or-inbox-open')).toBeNull()
    expect($('or-inbox-truncated')).not.toBeNull()
  })
})

describe('sorun sorumlusu', () => {
  const problem = (over = {}) => buildProblem({ assignee: null, ...over })

  it('alan yoksa (eski sunucu) satır çizilmez', () => {
    render(<ProblemAssignee teamId={12} problem={buildProblem()} canWork onChange={() => {}} />)
    expect($('or-problem-assignee')).toBeNull()
  })

  it('"Kendime ata" @me gönderir; seçimle atama opak kimlik; kaldırma null', async () => {
    const onChange = vi.fn()
    or().setProblemAssignee.mockImplementation(async (id, body) => ok({
      problem: problem({ version: 2, assignee: body.user_id == null ? null : { user_id: ME.user_id, name: ME.name, active: true, deleted: false, is_me: true } }),
    }))
    const { rerender } = render(<ProblemAssignee teamId={12} problem={problem()} canWork onChange={onChange} />)
    expect($('or-problem-assignee-none')).not.toBeNull()
    await act(async () => { fireEvent.click($('or-problem-assign-me')) })
    expect(or().setProblemAssignee).toHaveBeenCalledWith(55, { version: 1, user_id: ASSIGN_ME })
    expect(onChange).toHaveBeenLastCalledWith(expect.objectContaining({ version: 2 }))

    or().shareOptions.mockResolvedValue(ok({ people: [{ ...ME, is_me: true }, { ...OTHER, is_me: false }, { ...THIRD, is_me: false }] }))
    const assigned = problem({ version: 2, assignee: { user_id: ME.user_id, name: ME.name, active: true, deleted: false, is_me: true } })
    rerender(<ProblemAssignee teamId={12} problem={assigned} canWork onChange={onChange} />)
    expect($('or-problem-assign-me')).toBeNull()   // zaten bende
    fireEvent.click($('or-problem-assign'))
    await waitFor(() => expect(within($('or-problem-assign-form')).getByRole('combobox')).toBeTruthy())
    fireEvent.mouseDown(within($('or-problem-assign-form')).getByRole('combobox'))
    pick(screen.getByText(THIRD.name).closest('[role="option"]'))
    await act(async () => { fireEvent.click($('or-problem-assign-save')) })
    expect(or().setProblemAssignee).toHaveBeenLastCalledWith(55, { version: 2, user_id: THIRD.user_id })
    await act(async () => { fireEvent.click($('or-problem-assign-clear')) })
    expect(or().setProblemAssignee).toHaveBeenLastCalledWith(55, { version: 2, user_id: null })
  })

  it('409 güncel hâli okutur ve söyler; çözülmüş sorunda düğme yok; silinmiş / pasif rozet', async () => {
    const onChange = vi.fn()
    // eski sunucu: `current` yok, yalnız sürüm — sürüm ileri TAŞINMAZ, kart aynen geri verilir (sayfa yeniden okur)
    or().setProblemAssignee.mockResolvedValueOnce(fail(409, 'CONCURRENT_MODIFICATION', { current_version: 3, error: 'Başkası değiştirdi.' }))
    const { rerender } = render(<ProblemAssignee teamId={12} problem={problem({ version: 2 })} canWork onChange={onChange} />)
    await act(async () => { fireEvent.click($('or-problem-assign-me')) })
    expect(onChange).toHaveBeenCalledTimes(1)
    expect(onChange.mock.calls[0][0]).toMatchObject({ id: 55, version: 2 })
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.assign.changedMeanwhile']))

    rerender(<ProblemAssignee teamId={12} problem={problem({ status: 'RESOLVED', assignee: { user_id: null, name: 'Eski Çalışan', deleted: true } })} canWork onChange={onChange} />)
    expect($('or-problem-assignee-actions')).toBeNull()
    expect($('or-problem-assignee-name').textContent).toContain(TR['or.assign.deleted'])
    rerender(<ProblemAssignee teamId={12} problem={problem({ assignee: { user_id: OTHER.user_id, name: OTHER.name, active: false } })} canWork={false} onChange={onChange} />)
    expect($('or-problem-assignee-actions')).toBeNull()
    expect($('or-problem-assignee-name').textContent).toContain(TR['or.assign.passive'])
  })

  it('409 tam güncel sorunu (current) taşıyorsa kart yeniden okumadan onunla değişir ve kimin atandığı söylenir', async () => {
    const onChange = vi.fn()
    const assignee = { user_id: THIRD.user_id, name: THIRD.name, active: true, deleted: false, is_me: false }
    const current = { ...problem({ version: 7 }), assignee, comment_count: 3, severity: 'CRITICAL' }
    or().setProblemAssignee.mockResolvedValueOnce(fail(409, 'CONCURRENT_MODIFICATION', { current, error: 'Başkası değiştirdi.' }))
    render(<ProblemAssignee teamId={12} problem={problem({ version: 2 })} canWork onChange={onChange} />)
    await act(async () => { fireEvent.click($('or-problem-assign-me')) })
    expect(onChange).toHaveBeenCalledTimes(1)
    expect(onChange.mock.calls[0][0]).toEqual(current)                 // sunucunun TAM sorunu (yorum sayısı, önem dahil)
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.assign.changedTo'].replace('{0}', THIRD.name)))
    expect(document.body.textContent).not.toContain(TR['or.assign.changedMeanwhile'])
  })

  it('409 current sorumlusuz geldiyse "kaldırıldı" der; başka sorunun current\'ı kabul edilmez', async () => {
    const onChange = vi.fn()
    const current = { ...problem({ version: 4 }), assignee: null }
    or().setProblemAssignee.mockResolvedValueOnce(fail(409, 'CONCURRENT_MODIFICATION', { current }))
    render(<ProblemAssignee teamId={12} problem={problem({ version: 2, assignee: { user_id: OTHER.user_id, name: OTHER.name } })}
      canWork onChange={onChange} />)
    await act(async () => { fireEvent.click($('or-problem-assign-clear')) })
    expect(onChange.mock.calls[0][0]).toEqual(current)
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.assign.clearedMeanwhile']))

    onChange.mockClear()
    or().setProblemAssignee.mockResolvedValueOnce(fail(409, 'CONCURRENT_MODIFICATION', { current: { ...current, id: 99 } }))
    await act(async () => { fireEvent.click($('or-problem-assign-me')) })
    expect(onChange).toHaveBeenCalledTimes(1)
    expect(onChange.mock.calls[0][0]).toMatchObject({ id: 55, version: 2 })   // sürüm ileri taşınmadı
  })
})
