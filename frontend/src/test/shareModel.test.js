import { describe, it, expect } from 'vitest'
import {
  addIds, assignedToMe, assigneeOf, chipGroups, conflictProblem, hasId, hourText, isOldServer, notifiedRows, pickableId, reasonKey,
  searchable, selectedPeople, shareBody, shareFromUrl, shareSummary, stampText, toggleId,
} from '../components/oncallroutine/share/shareModel.js'

/** Kişiye bildir — saf kurallar (2026-12-02). */
describe('shareModel', () => {
  it('reasonKey: bilinen kod kendi anahtarı, bilinmeyen / boş kod genel metin (ham kod basılmaz)', () => {
    expect(reasonKey('RECENTLY_NOTIFIED')).toBe('or.share.reason.RECENTLY_NOTIFIED')
    expect(reasonKey('SKIPPED')).toBe('or.share.reason.unknown')
    expect(reasonKey(null)).toBe('or.share.reason.unknown')
  })

  it('shareBody: kaynak türüne göre tek kimlik alanı; boş mesaj gönderilmez, mesaj kırpılır', () => {
    expect(shareBody({ kind: 'PROBLEM', problemId: 55 }, ['u-1'], '  ')).toEqual({ source: 'PROBLEM', user_ids: ['u-1'], problem_id: 55 })
    expect(shareBody({ kind: 'ITEM_NOTE', itemId: 9 }, ['u-1', 'u-2'], ' Bakar mısın? '))
      .toEqual({ source: 'ITEM_NOTE', user_ids: ['u-1', 'u-2'], item_id: 9, message: 'Bakar mısın?' })
    expect(shareBody({ kind: 'DAY_NOTE', day: '2026-11-26' }, [], null)).toEqual({ source: 'DAY_NOTE', user_ids: [], day: '2026-11-26' })
  })

  it('toggleId / hasId: ekler, çıkarır; sınır doluysa AYNI dizi; kimliksiz seçilemez; opak / sayısal fark yok', () => {
    const a = toggleId([], 'u-1', 2)
    expect(a).toEqual(['u-1'])
    expect(toggleId(a, 'u-1', 2)).toEqual([])
    const full = ['u-1', 'u-2']
    expect(toggleId(full, 'u-3', 2)).toBe(full)
    expect(toggleId(full, null, 2)).toBe(full)
    expect(hasId([11], '11')).toBe(true)
    expect(hasId(null, 'u-1')).toBe(false)
  })

  it('addIds: seçili olanlar atlanır, sınırı aşanlar sayılır', () => {
    expect(addIds(['u-1'], ['u-1', 'u-2', 'u-3'], 2)).toEqual({ list: ['u-1', 'u-2'], added: 1, dropped: 1 })
    expect(addIds(undefined, [null, 'u-9'])).toEqual({ list: ['u-9'], added: 1, dropped: 0 })
  })

  it('pickableId: silinmiş / pasif kişi seçilemez', () => {
    expect(pickableId({ user_id: 'u-1' })).toBe('u-1')
    expect(pickableId({ user_id: 'u-1', active: false })).toBeNull()
    expect(pickableId({ user_id: 'u-1', deleted: true })).toBeNull()
    expect(pickableId({ name: 'Silinmiş' })).toBeNull()
  })

  it('shareSummary: alıcı satırları ve sayılar; sayı yoksa satırlardan; okunamayan yanıt null', () => {
    const s = shareSummary({
      sent: 1, skipped: 1,
      recipients: [
        { user_id: 'u-1', name: 'Ayşe', external: false, skipped: null, mail: 'queued', push: 'skipped', push_reason: 'OPTED_OUT' },
        { user_id: 'u-2', name: ' ', external: true, skipped: 'RECENTLY_NOTIFIED', mail: 'skipped', push: 'skipped' },
      ],
    })
    expect(s.sent).toBe(1)
    expect(s.skipped).toBe(1)
    expect(s.rows[0]).toMatchObject({ name: 'Ayşe', mail: 'queued', push: 'skipped', pushReason: 'OPTED_OUT', skipped: null })
    expect(s.rows[1]).toMatchObject({ name: null, external: true, skipped: 'RECENTLY_NOTIFIED' })
    expect(shareSummary({ recipients: [{ skipped: 'SELF' }, { mail: 'queued' }] })).toMatchObject({ sent: 1, skipped: 1 })
    expect(shareSummary({})).toBeNull()
    expect(shareSummary(null)).toBeNull()
  })

  it('isOldServer: 405 ya da kodsuz / NOT_FOUND 404; başka 404 kodu ve başarı eski sunucu değil', () => {
    expect(isOldServer({ success: false, status: 405 })).toBe(true)
    expect(isOldServer({ success: false, status: 404 })).toBe(true)
    expect(isOldServer({ success: false, status: 404, code: 'NOT_FOUND' })).toBe(true)
    expect(isOldServer({ success: false, status: 404, code: 'PROBLEM_NOT_FOUND' })).toBe(false)
    expect(isOldServer({ success: false, status: 500 })).toBe(false)
    expect(isOldServer({ success: true, status: 200 })).toBe(false)
    expect(isOldServer(null)).toBe(false)
  })

  it('searchable: 2–100 anlamlı karakter', () => {
    expect(searchable('a')).toBe(false)
    expect(searchable('  ay ')).toBe(true)
    expect(searchable('x'.repeat(101))).toBe(false)
    expect(searchable(null)).toBe(false)
  })

  it('shareFromUrl: yalnız 1–18 haneli rakam', () => {
    expect(shareFromUrl('?tab=oncallroutines&or_share=123')).toBe('123')
    expect(shareFromUrl('?or_share=12a')).toBeNull()
    expect(shareFromUrl('?or_share=' + '9'.repeat(19))).toBeNull()
    expect(shareFromUrl('')).toBeNull()
  })

  it('notifiedRows: alan yok → null (eski sunucu); satırlar ATAMA / BİLDİRİM ve görülme zamanıyla', () => {
    expect(notifiedRows({})).toBeNull()
    const rows = notifiedRows({ notified: [
      { user_id: 'u-1', name: 'Ayşe', kind: 'SHARE', seen_at: '2026-11-26T07:42:00Z', is_me: true },
      { user_id: 'u-2', name: '', kind: 'ASSIGN', seen_at: null, external: true },
    ] })
    expect(rows).toHaveLength(2)
    expect(rows[0]).toMatchObject({ name: 'Ayşe', kind: 'SHARE', seenAt: '2026-11-26T07:42:00Z', isMe: true })
    expect(rows[1]).toMatchObject({ name: null, kind: 'ASSIGN', seenAt: null, external: true })
  })

  it('assigneeOf / assignedToMe', () => {
    expect(assigneeOf({ assignee: null })).toBeNull()
    expect(assigneeOf({ assignee: { user_id: 'u-1', name: 'Ayşe', active: false, is_me: true } }))
      .toEqual({ userId: 'u-1', name: 'Ayşe', active: false, deleted: false, isMe: true })
    expect(assigneeOf({ assignee: { user_id: null, name: 'Eski Kişi', deleted: true } })).toMatchObject({ deleted: true, userId: null })
    const list = [{ id: 1, assignee: { is_me: true } }, { id: 2, assignee: null }, { id: 3 }]
    expect(assignedToMe(list).map((p) => p.id)).toEqual([1])
  })

  it('conflictProblem: 409 tam güncel sorunu (current) döndürür; alan yoksa / bozuksa null — sürüm ileri taşınmaz', () => {
    const pr = { id: 9, version: 2, assignee: null, status: 'OPEN' }
    const cur = { id: 9, version: 5, status: 'RESOLVED', severity: 'HIGH', assignee: { user_id: 'u-7', name: 'Selin', is_me: false } }
    expect(conflictProblem(pr, { code: 'CONCURRENT_MODIFICATION', current: cur })).toBe(cur)
    expect(conflictProblem({ ...pr, id: '9' }, { current: cur })).toBe(cur)     // kimlik metin / sayı farkı önemsiz
    // eski sunucu: yalnız sürüm / sorumlu alanları — sürüm ileri taşınmaz, yeniden okumaya düş
    expect(conflictProblem(pr, { current_version: 6, current_assignee: null })).toBeNull()
    expect(conflictProblem(pr, { current_version: 6 })).toBeNull()
    expect(conflictProblem(pr, {})).toBeNull()
    expect(conflictProblem(pr, { current: 'bozuk' })).toBeNull()
    expect(conflictProblem(pr, { current: [cur] })).toBeNull()
    expect(conflictProblem(pr, { current: { ...cur, id: 10 } })).toBeNull()    // başka sorun
    expect(conflictProblem(pr, { current: { ...cur, id: null } })).toBeNull()
    expect(conflictProblem(pr, { current: { ...cur, version: '5' } })).toBeNull()
    expect(conflictProblem(pr, { current: { ...cur, version: 5.5 } })).toBeNull()
    expect(conflictProblem(null, { current: cur })).toBeNull()
    expect(conflictProblem(pr, null)).toBeNull()
  })

  it('chipGroups: nöbetçi / yöneticiler / ilgili kişiler; kendisi, pasif ve silinmiş ilgili kişi çıkar', () => {
    const g = chipGroups({
      oncall: { user_id: 'u-1', name: 'Nöbetçi' },
      managers: [{ user_id: 'u-2', name: 'Lider' }, { user_id: 'u-me', name: 'Ben', is_me: true }],
      contacts: [{ user_id: 'u-3', name: 'DB', external: true }, { user_id: 'u-4', active: false }, { user_id: null, deleted: true }],
    })
    expect(g.map((x) => x.key)).toEqual(['oncall', 'managers', 'contacts'])
    expect(g[1].ids).toEqual(['u-2'])
    expect(g[2].ids).toEqual(['u-3'])
    expect(chipGroups({ oncall: { user_id: 'u-me', is_me: true } })).toEqual([])
    expect(chipGroups(null)).toEqual([])
  })

  it('selectedPeople: havuzdan ad / takım dışı bilgisi; bilinmeyen kişi adsız', () => {
    const out = selectedPeople(['u-1', 'u-9'], [{ user_id: 'u-1', name: 'Ayşe', external: true, team_name: 'DB' }])
    expect(out).toEqual([
      { id: 'u-1', name: 'Ayşe', external: true, teamName: 'DB' },
      { id: 'u-9', name: null, external: false, teamName: null },
    ])
  })

  it('stampText / hourText: İstanbul saati; bölgesiz damga UTC sayılır; okunamayan boş', () => {
    expect(hourText('2026-11-26T07:42:00Z')).toBe('10:42')
    expect(hourText('2026-11-26T07:42:00')).toBe('10:42')
    expect(stampText('2026-11-26T07:42:00Z')).toContain('10:42')
    expect(hourText('dün')).toBe('')
    expect(stampText(null)).toBe('')
  })
})
