import { describe, it, expect } from 'vitest'
import { isoWeekInfo } from '../utils/isoWeek.js'
import {
  DAY_MS, serverFlag, serverMs, normaliseEditDays, rejectedEditUntil, withinRejectedEdit, canModifyReport,
  editableByRejectedWindow, canDeleteReport, canApproveReport, inApprovalQueue, canWithdrawReport, approversInfo,
  mergeDetailFlags, DETAIL_FLAG_KEYS,
} from '../components/weekly/weeklyRules.js'
import { carryNumbers, hasCarryNumbers, insertMarkdown, trimNewlines, CARRY_FIELDS } from '../components/weekly/weeklyCarry.js'
import {
  referencedImageIds, imageUsage, imageFilesFrom, pastedImageName, MAX_FILES_PER_DROP, IMAGE_QUALITY, DEFAULT_IMAGE_QUALITY,
} from '../components/weekly/weeklyImages.js'
import { recipientsFor, personText, KNOWN_PROBLEMS, PROBLEM_KINDS } from '../components/weekly/weeklyRecipients.js'
import {
  readFacts, cellText, cellMd, factsToMarkdown, factSummary, factRowKey, durationText, FACT_COLUMNS, FACT_KINDS, MAX_FACT_ROWS,
} from '../components/weekly/weeklyFacts.js'
import { approvalQueue } from '../components/weekly/weeklyModel.js'
import { acquireRequest, releaseRequest } from '../components/weekly/weeklyJoin.js'

// Haftalık rapor zenginleştirme paket 1 + 2 + 3 (2026-11-26) — saf modeller.
const t = (k, ...a) => (a.length ? `${k}(${a.join(',')})` : k)
const NOW = Date.now()
const cur = isoWeekInfo()
const IN_WINDOW = { report_year: cur.year, week_no: cur.week }
const OLD_WEEK = { report_year: cur.year - 2, week_no: 10 }          // pencere dışı (iki yıl önce)
const R = (o) => ({ id: 1, team_id: 5, status: 'DRAFT', ...IN_WINDOW, ...o })
const iso = (ms) => new Date(ms).toISOString().slice(0, 19)            // sunucu biçimi: saat dilimi eksiz UTC
const MEMBER = { isAdmin: false, isAudit: false, isTeamAdmin: false, teamId: 5, rejectedEditDays: 7 }
const ADMIN = { isAdmin: true, teamId: null, rejectedEditDays: 7 }
const AUDIT = { isAudit: true, teamId: 5, rejectedEditDays: 7 }

describe('weeklyRules — yardımcılar', () => {
  it('serverFlag yalnız boolean okur; serverMs eksiz UTC / ISO / bozuk / çok uzun', () => {
    expect(serverFlag({ can_edit: false }, 'can_edit')).toBe(false)
    expect(serverFlag({ can_edit: 'true' }, 'can_edit')).toBeNull()
    expect(serverFlag(null, 'can_edit')).toBeNull()
    expect(serverMs('2026-11-20T10:00:00')).toBe(Date.parse('2026-11-20T10:00:00Z'))
    expect(serverMs('2026-11-20T10:00:00+03:00')).toBe(Date.parse('2026-11-20T07:00:00Z'))
    expect(serverMs('bozuk')).toBeNaN()
    expect(serverMs('x'.repeat(41))).toBeNaN()
    expect(serverMs(null)).toBeNaN()
  })

  it('normaliseEditDays: 0–60 tamsayı; negatif / ondalık / metin → 0; üstü 60', () => {
    expect(normaliseEditDays(7)).toBe(7)
    expect(normaliseEditDays('7')).toBe(7)
    expect(normaliseEditDays(0)).toBe(0)
    expect(normaliseEditDays(-3)).toBe(0)
    expect(normaliseEditDays(2.5)).toBe(0)
    expect(normaliseEditDays('abc')).toBe(0)
    expect(normaliseEditDays(999)).toBe(60)
    expect(normaliseEditDays(undefined)).toBe(0)
  })
})

describe('weeklyRules — P4 iade sonrası düzeltme süresi', () => {
  const rejectedAt = iso(NOW - 2 * DAY_MS)

  it('rejectedEditUntil: rejected_at + gün; sunucunun edit_until\'u önceliklidir; yalnız DRAFT | REJECTED', () => {
    const r = R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt })
    expect(rejectedEditUntil(r, 7)).toBe(serverMs(rejectedAt) + 7 * DAY_MS)
    expect(rejectedEditUntil({ ...r, edit_until: '2030-01-01T00:00:00' }, 7)).toBe(serverMs('2030-01-01T00:00:00'))
    // sunucu alanı gönderdi ama null: süre işlemiyor (sunucunun ayarı / saati kazanır), istemci hesaplamaz
    expect(rejectedEditUntil({ ...r, edit_until: null }, 7)).toBeNull()
    expect(withinRejectedEdit({ ...r, edit_until: null }, 7, NOW)).toBe(false)
    // bozuk değer de "süre yok"
    expect(rejectedEditUntil({ ...r, edit_until: 'dün' }, 7)).toBeNull()
    // ilk kayıt REJECTED'ı DRAFT'a çevirir — kural duruma değil rejected_at'e bakar
    expect(rejectedEditUntil({ ...r, status: 'DRAFT' }, 7)).toBe(serverMs(rejectedAt) + 7 * DAY_MS)
    expect(rejectedEditUntil({ ...r, status: 'PENDING_APPROVAL' }, 7)).toBeNull()
    expect(rejectedEditUntil({ ...r, rejected_at: null }, 7)).toBeNull()
    expect(rejectedEditUntil(r, 0)).toBeNull()           // gün sayısı bilinmiyor → bugünkü kural
  })

  it('withinRejectedEdit: süre içinde true, dolunca false', () => {
    const r = R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt })
    expect(withinRejectedEdit(r, 7, NOW)).toBe(true)
    expect(withinRejectedEdit(r, 1, NOW)).toBe(false)
  })

  it('canModifyReport: sunucu can_edit kazanır; yoksa bugünkü kural ∨ iade süresi (kendi takımı)', () => {
    // sunucu bayrağı
    expect(canModifyReport(R({ ...OLD_WEEK, can_edit: true }), MEMBER, NOW)).toBe(true)
    expect(canModifyReport(R({ can_edit: false }), MEMBER, NOW)).toBe(false)
    // bayrak yok (eski pod): hafta penceresi
    expect(canModifyReport(R(), MEMBER, NOW)).toBe(true)
    expect(canModifyReport(R({ ...OLD_WEEK }), MEMBER, NOW)).toBe(false)
    // pencere dışı + iade süresi açık
    expect(canModifyReport(R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt }), MEMBER, NOW)).toBe(true)
    // başka takım asla
    expect(canModifyReport(R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt, team_id: 9 }), MEMBER, NOW)).toBe(false)
    // gün sayısı sunucudan öğrenilmediyse (0) eski kural
    expect(canModifyReport(R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt }), { ...MEMBER, rejectedEditDays: 0 }, NOW)).toBe(false)
    // AUDIT asla — sunucu true dese bile
    expect(canModifyReport(R({ can_edit: true }), AUDIT, NOW)).toBe(false)
    // global yönetici her hafta
    expect(canModifyReport(R({ ...OLD_WEEK, status: 'APPROVED' }), ADMIN, NOW)).toBe(true)
  })

  it('editableByRejectedWindow: yalnız pencere dışı + süre açık + düzenlenebilir; global yönetici için yok', () => {
    const r = R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt })
    expect(editableByRejectedWindow(r, MEMBER, NOW)).toBe(true)
    expect(editableByRejectedWindow(R({ status: 'REJECTED', rejected_at: rejectedAt }), MEMBER, NOW)).toBe(false) // pencere içinde
    expect(editableByRejectedWindow(r, ADMIN, NOW)).toBe(false)
    expect(editableByRejectedWindow({ ...r, can_edit: false }, MEMBER, NOW)).toBe(false)
  })

  it('canDeleteReport: iade süresi silmeyi AÇMAZ; sunucu can_delete kazanır', () => {
    const r = R({ ...OLD_WEEK, status: 'REJECTED', rejected_at: rejectedAt })
    expect(canDeleteReport(r, { ...MEMBER, isTeamAdmin: true })).toBe(false)
    expect(canDeleteReport(R(), { ...MEMBER, isTeamAdmin: true })).toBe(true)
    expect(canDeleteReport(R(), MEMBER)).toBe(false)                   // üye silemez
    expect(canDeleteReport({ ...r, can_delete: true }, MEMBER)).toBe(true)
    expect(canDeleteReport(R({ can_delete: false }), ADMIN)).toBe(false)
  })
})

describe('weeklyRules — P1 onay, P3 geri çekme', () => {
  it('canApproveReport: bayrak kazanır; bayrak yoksa AUDIT dışı herkes (sunucu doğrular)', () => {
    expect(canApproveReport(R({ can_approve: false }), ADMIN)).toBe(false)
    expect(canApproveReport(R({ can_approve: true }), MEMBER)).toBe(true)
    expect(canApproveReport(R(), MEMBER)).toBe(true)
    expect(canApproveReport(R({ can_approve: true }), AUDIT)).toBe(false)
  })

  it('inApprovalQueue / approvalQueue: yalnız PENDING; bayrak varsa o, yoksa eski takım kuralı', () => {
    const list = [
      R({ id: 1, status: 'PENDING_APPROVAL', can_approve: true, team_id: 9 }),
      R({ id: 2, status: 'PENDING_APPROVAL', can_approve: false }),
      R({ id: 3, status: 'PENDING_APPROVAL' }),
      R({ id: 4, status: 'PENDING_APPROVAL', team_id: 9 }),
      R({ id: 5, status: 'DRAFT', can_approve: true }),
    ]
    expect(list.filter((r) => inApprovalQueue(r, MEMBER)).map((r) => r.id)).toEqual([1, 3])
    expect(approvalQueue(list, MEMBER).map((r) => r.id)).toEqual([1, 3])
    expect(approvalQueue(list, ADMIN).map((r) => r.id)).toEqual([1, 3, 4])
    expect(approvalQueue(list, AUDIT)).toEqual([])
  })

  it('canWithdrawReport: yalnız PENDING; bayrak kazanır; yoksa takım + zaman kuralı; AUDIT asla', () => {
    const p = R({ status: 'PENDING_APPROVAL' })
    expect(canWithdrawReport(p, MEMBER, NOW)).toBe(true)
    expect(canWithdrawReport({ ...p, team_id: 9 }, MEMBER, NOW)).toBe(false)
    expect(canWithdrawReport({ ...p, ...OLD_WEEK }, MEMBER, NOW)).toBe(false)
    expect(canWithdrawReport({ ...p, ...OLD_WEEK, rejected_at: iso(NOW - DAY_MS) }, MEMBER, NOW)).toBe(true) // iade süresi
    expect(canWithdrawReport({ ...p, ...OLD_WEEK }, ADMIN, NOW)).toBe(true)
    expect(canWithdrawReport({ ...p, can_withdraw: false }, ADMIN, NOW)).toBe(false)
    expect(canWithdrawReport({ ...p, team_id: 9, can_withdraw: true }, MEMBER, NOW)).toBe(true)
    expect(canWithdrawReport({ ...p, can_withdraw: true }, AUDIT, NOW)).toBe(false)
    expect(canWithdrawReport(R({ status: 'APPROVED', can_withdraw: true }), MEMBER, NOW)).toBe(false)
  })

  it('approversInfo: okunamadı ≠ yok; eski pod (alan yok) null; boş ad / tekrar / bilinmeyen tür', () => {
    expect(approversInfo({ approvers_unreadable: true, approvers: null })).toEqual({ state: 'unreadable' })
    expect(approversInfo({})).toBeNull()
    const info = approversInfo({
      approvers: [{ name: 'Ayşe', kind: 'po' }, { name: ' Ayşe ', kind: 'po' }, { name: '', kind: 'po' }, { name: 'Ali', kind: 'yeni_tür' }, 'Veli'],
      approvers_total: 7,
    })
    expect(info.state).toBe('ok')
    expect(info.list).toEqual([{ name: 'Ayşe', kind: 'po' }, { name: 'Ali', kind: null }, { name: 'Veli', kind: null }])
    expect(info.total).toBe(7)
    expect(info.more).toBe(4)
    expect(approversInfo({ approvers: [] })).toEqual({ state: 'ok', list: [], total: 0, more: 0 })
    // tutarsız toplam (listeden küçük) yok sayılır
    expect(approversInfo({ approvers: [{ name: 'A' }, { name: 'B' }], approvers_total: 1 }).total).toBe(2)
  })

  it('mergeDetailFlags: yalnız gelen alanlar; sarmalayıcı varlığı ezer; eski pod değiştirmez', () => {
    const rep = { id: 3, can_edit: true, title: 'x' }
    expect(mergeDetailFlags(rep, { report: rep })).toEqual(rep)
    expect(mergeDetailFlags(rep, { can_edit: false, approvers: [], other: 1 })).toEqual({ ...rep, can_edit: false, approvers: [] })
    expect(mergeDetailFlags(null, { can_edit: true })).toBeNull()
    expect(DETAIL_FLAG_KEYS).toContain('edit_until')
  })
})

describe('weeklyCarry — P7 sayıları devral + Markdown ekleme', () => {
  const content = { item1: { urgent: 0, high: 2, medium: '', low: null, total: 2, status_counts: { working: 0, planned: 5 } }, item2: { open_incidents: 0, problem_records: 1, postmortems: null } }
  const prev = { item1: { urgent: 3, high: 9, medium: 4, low: 1, status_counts: { working: 6, planned: 1, on_hold: 2, done: 0 } }, item2: { open_incidents: 4, problem_records: 2, postmortems: 1 } }

  it("'empty' yalnız boş / 0 alanları doldurur, önem toplamını yeniden türetir; içerik değiştirilmez", () => {
    const snapshot = structuredClone(content)
    const { next, changed } = carryNumbers(content, prev, 'item1', 'empty')
    expect(content).toEqual(snapshot)                         // saf: girdi değişmez
    expect(next.item1).toMatchObject({ urgent: 3, high: 2, medium: 4, low: 1, total: 10 })
    expect(next.item1.status_counts).toMatchObject({ working: 6, planned: 5, on_hold: 2 })
    expect(changed.sort()).toEqual(['low', 'medium', 'on_hold', 'urgent', 'working'])
    expect(next.item1.status_counts.done).toBeUndefined()      // geçen haftanın 0'ı boş alana yazılmaz
  })

  it("'overwrite' dolu alanların da üzerine yazar; aynı değerler değişiklik sayılmaz", () => {
    const { next, changed } = carryNumbers(content, prev, 'item2', 'overwrite')
    expect(next.item2).toEqual({ open_incidents: 4, problem_records: 2, postmortems: 1 })
    expect(changed).toEqual(['open_incidents', 'problem_records', 'postmortems'])
    const again = carryNumbers(next, prev, 'item2', 'overwrite')
    expect(again.changed).toEqual([])
    expect(again.next).toBe(next)                             // değişen yoksa aynı nesne
  })

  it('bozuk / negatif / dev değerler; sayı taşımayan bölüm; eksik geçen hafta', () => {
    const { next } = carryNumbers({ item2: {} }, { item2: { open_incidents: -2, problem_records: 'abc', postmortems: 9999999 } }, 'item2', 'empty')
    expect(next.item2).toEqual({ postmortems: 100000 })       // tavan (STATUS_COUNT_MAX)
    expect(carryNumbers(content, prev, 'item3').changed).toEqual([])
    expect(carryNumbers(content, null, 'item1').next).toBe(content)
    expect(Object.keys(CARRY_FIELDS)).toEqual(['item1', 'item2'])
  })

  it('hasCarryNumbers: en az bir alan > 0', () => {
    expect(hasCarryNumbers(prev, 'item1')).toBe(true)
    expect(hasCarryNumbers({ item2: { open_incidents: 0 } }, 'item2')).toBe(false)
    expect(hasCarryNumbers(prev, 'item3')).toBe(false)
    expect(hasCarryNumbers(null, 'item1')).toBe(false)
  })

  it('insertMarkdown: imlece (seçimi değiştirerek) ya da sona; boş satırlarla çevrelenir; sonraki imleç blok sonu', () => {
    expect(insertMarkdown('', '| a |', null)).toEqual({ value: '| a |\n', caret: { start: 6, end: 6 }, at: 'end' })
    expect(insertMarkdown('önce', 'X', null).value).toBe('önce\n\nX\n')
    const r = insertMarkdown('ab SEÇ cd', 'X', { start: 3, end: 6 })
    expect(r.value).toBe('ab \n\nX\n\n cd')
    expect(r.caret.start).toBe('ab \n\nX\n\n'.length)
    expect(insertMarkdown('a\n\n', 'X', { start: 3, end: 3 }).value).toBe('a\n\nX\n')
    // bozuk imleç → sona
    expect(insertMarkdown('abc', 'X', { start: 99, end: 1 }).value).toBe('abc\n\nX\n')
    // boş blok → değişmez
    expect(insertMarkdown('abc', '\n\n', { start: 1, end: 1 })).toEqual({ value: 'abc', caret: { start: 1, end: 1 }, at: null })
  })

  it('trimNewlines doğrusal; uzun metinde hızlı', () => {
    expect(trimNewlines('\r\n\nab\n\n')).toBe('ab')
    const big = '\n'.repeat(200000) + 'x' + '\n'.repeat(200000)
    const t0 = performance.now()
    expect(trimNewlines(big)).toBe('x')
    expect(performance.now() - t0).toBeLessThan(500)
  })
})

describe('weeklyImages — P8 / P9 / P10', () => {
  it('referencedImageIds: içerik nesnesi ve JSON metni; tam kimlik eşleşmesi', () => {
    const ids = referencedImageIds(
      { a: '![x](/api/weekly-reports/images/12) ve ![y](/api/weekly-reports/images/7)' },
      '{"b":"/api/weekly-reports/images/30"}',
      null,
    )
    expect([...ids].sort((a, b) => a - b)).toEqual([7, 12, 30])
  })

  it('imageUsage: kaydedilmemiş metinden çıkarılan görsel silinemez; kayıtlı bilinmiyorsa kullanılıyor sayılır', () => {
    const imgs = [{ id: 1 }, { id: 2 }, { id: 3 }, { id: 'bozuk' }]
    const live = { t: '/api/weekly-reports/images/1' }
    const saved = JSON.stringify({ t: '/api/weekly-reports/images/2' })
    const rows = imageUsage(imgs, live, saved)
    expect(rows.map((r) => [r.id, r.usedNow, r.usedSaved, r.deletable])).toEqual([
      [3, false, false, true], [1, true, false, false], [2, false, true, false],
    ])
    expect(imageUsage(imgs, live, null).every((r) => !r.deletable)).toBe(true)
    expect(imageUsage(null, live, saved)).toEqual([])
  })

  it('imageFilesFrom: yalnız kabul edilen türler, en çok 10, fazlası sayılır; files yoksa items', () => {
    const f = (type, name = 'a') => ({ type, name })
    const many = Array.from({ length: 13 }, (_, i) => f('image/png', `p${i}.png`))
    const r = imageFilesFrom({ files: [...many, f('application/pdf')] })
    expect(r.files).toHaveLength(MAX_FILES_PER_DROP)
    expect(r.dropped).toBe(3)
    const fromItems = imageFilesFrom({ files: [], items: [{ kind: 'file', getAsFile: () => f('image/JPEG') }, { kind: 'string' }] })
    expect(fromItems.files).toHaveLength(1)
    expect(imageFilesFrom(null)).toEqual({ files: [], dropped: 0 })
  })

  it('pastedImageName: adsız pano görseline zaman damgalı ad; gerçek ad korunur', () => {
    const now = new Date(2026, 10, 26, 9, 5, 7)
    expect(pastedImageName({ name: 'image.png', type: 'image/png' }, now)).toBe('ekran-goruntusu-20261126-090507.png')
    expect(pastedImageName({ name: '', type: 'image/jpeg' }, now)).toBe('ekran-goruntusu-20261126-090507.jpg')
    expect(pastedImageName({ name: 'tablo.png', type: 'image/png' }, now)).toBe('tablo.png')
  })

  it('kalite seçenekleri: e-posta varsayılan, okunaklı daha büyük', () => {
    expect(DEFAULT_IMAGE_QUALITY).toBe('mail')
    expect(IMAGE_QUALITY.legible.maxDim).toBeGreaterThan(IMAGE_QUALITY.mail.maxDim)
    expect(IMAGE_QUALITY.legible.targetBytes).toBeGreaterThan(IMAGE_QUALITY.mail.targetBytes)
  })
})

describe('weeklyRecipients — P12 alıcı önizlemesi', () => {
  const data = {
    submit: { to: [{ name: 'Ayşe PO', email: 'ayse@x' }, { name: '', email: 'AYSE@x' }, 'bos@x', '', null], cc: [], passive_hidden: 2 },
    approve: { to: [], cc: [{ name: 'Takım', email: 'takim@x' }], passive_hidden: 0 },
    reject: { unreadable: true, to: [] },
    problems: ['MANAGER_CONTACT_MISSING', 'PO_RECIPIENTS_PASSIVE', 'YENI_KOD', 'REJECT_UNREADABLE', 'kötü kod', 'YENI_KOD'],
  }

  it('tür bloğu: kişiler (büyük/küçük harf tekrarı düşer), CC, pasif sayısı, türü ilgilendiren kodlar', () => {
    const s = recipientsFor(data, 'submit')
    expect(s.to).toEqual([{ name: 'Ayşe PO', email: 'ayse@x' }, { name: '', email: 'bos@x' }])
    expect(s.passiveHidden).toBe(2)
    expect(s.problems).toEqual(['PO_RECIPIENTS_PASSIVE', 'YENI_KOD'])   // bilinmeyen kod her pencerede
    const a = recipientsFor(data, 'approve')
    expect(a.to).toEqual([])                                          // alıcı yok (okunamadı DEĞİL)
    expect(a.unreadable).toBeUndefined()
    expect(a.cc).toHaveLength(1)
    expect(a.problems).toEqual(['MANAGER_CONTACT_MISSING', 'YENI_KOD'])
  })

  it('okunamayan blok / bozuk yanıt / bilinmeyen tür → unreadable (asla "alıcı yok"); _UNREADABLE kodu düşer', () => {
    expect(recipientsFor(data, 'reject')).toEqual({ unreadable: true, problems: ['YENI_KOD'] })
    expect(recipientsFor(null, 'submit').unreadable).toBe(true)
    expect(recipientsFor([], 'submit').unreadable).toBe(true)
    expect(recipientsFor({ submit: { to: 'x' } }, 'submit').unreadable).toBe(true)
    expect(recipientsFor(data, 'bilinmeyen').unreadable).toBe(true)
  })

  it('her bilinen kodun bir türü var; personText', () => {
    for (const c of KNOWN_PROBLEMS) expect(PROBLEM_KINDS[c]?.length).toBeGreaterThan(0)
    expect(personText({ name: 'A', email: 'a@x' })).toBe('A · a@x')
    expect(personText({ name: '', email: 'a@x' })).toBe('a@x')
    expect(personText(null)).toBe('')
  })
})

describe('weeklyFacts — P15 sistemden ekle', () => {
  it('readFacts: rows / items; nesne olmayan satır atılır; 50 tavanı → truncated; partial', () => {
    expect(readFacts(null)).toBeNull()
    expect(readFacts({ rows: 'x' })).toBeNull()
    expect(readFacts([])).toBeNull()
    const many = Array.from({ length: 60 }, (_, i) => ({ id: i }))
    const r = readFacts({ rows: [...many, null, 3] })
    expect(r.rows).toHaveLength(MAX_FACT_ROWS)
    expect(r.truncated).toBe(true)
    expect(readFacts({ items: [{ id: 1 }], truncated: false, coverage_note: 'partial' })).toEqual({ rows: [{ id: 1 }], truncated: false, partial: true })
  })

  it('cellText: tarih (İstanbul), süre, evet/hayır, önem/durum/postmortem etiketleri, sürüyor, kapsam', () => {
    const inc = FACT_COLUMNS.incidents
    const col = (id, kind = inc) => kind.find((c) => c.id === id)
    expect(cellText(col('occurred'), { occurred_at: '2026-11-20T10:00:00' }, t)).toBe('2026-11-20 13:00')
    expect(cellText(col('occurred'), { occurred_at: 'bozuk' }, t)).toBe('')
    expect(cellText(col('duration'), { duration_minutes: 45 }, t)).toBe('wr.facts.dur.min(45)')
    expect(cellText(col('duration'), { duration_minutes: 130 }, t)).toBe('wr.facts.dur.hour(2,10)')
    expect(cellText(col('sla'), { sla_breached: true }, t)).toBe('wr.facts.yes')
    expect(cellText(col('sla'), {}, t)).toBe('')
    expect(cellText(col('severity'), { severity: 'high' }, t)).toBe('inc.sevHIGH')
    expect(cellText(col('severity'), { severity: 'YENI' }, t)).toBe('wr.facts.other')   // bilinmeyen kod ham yazılmaz (L5)
    expect(cellText(col('status'), { status: 'RESOLVED' }, t)).toBe('inc.stRESOLVED')
    expect(cellText(col('postmortem'), { postmortem_status: null }, t)).toBe('wr.facts.noPostmortem')
    expect(cellText(col('postmortem'), {}, t)).toBe('')                  // alan hiç yok → boş, "yok" DEĞİL
    expect(cellText(col('duration'), { duration_minutes: null }, t)).toBe('')  // süre bilinmiyor → 0 dk DEĞİL
    expect(cellText(col('postmortem'), { postmortem_status: 'IN_REVIEW' }, t)).toBe('pm.status.IN_REVIEW')
    const out = FACT_COLUMNS.outages
    expect(cellText(col('ended', out), { resolved_at: '2026-11-20T10:00:00', open: true }, t)).toBe('wr.facts.ongoing')
    expect(cellText(col('ended', out), { resolved_at: null }, t)).toBe('wr.facts.ongoing')
    expect(cellText(col('level', out), { level: 'CRITICAL' }, t)).toBe('alh.level.critical')
    expect(cellText(col('duration', out), { minutes_in_week: 3000 }, t)).toBe('wr.facts.dur.day(2,2)')
    const mt = FACT_COLUMNS.maintenance
    expect(cellText(col('scope', mt), { all_monitors: true }, t)).toBe('wr.facts.allMonitors')
    expect(cellText(col('scope', mt), { all_monitors: false }, t)).toBe('wr.facts.someMonitors')
    expect(cellText(FACT_COLUMNS.renewals.find((c) => c.id === 'newExpiry'), { new_not_after: '2027-01-31' }, t)).toBe('2027-01-31')
    expect(durationText(-1, t)).toBe('')
  })

  it('cellMd: satır sonu, | kaçışı, 300 karakter', () => {
    expect(cellMd('a|b\nc')).toBe('a\\|b c')
    expect(cellMd('x'.repeat(400))).toHaveLength(300)
  })

  it('factsToMarkdown: başlık + tablo; tamamen boş sütun atılır; satır yoksa boş', () => {
    const rows = [{ id: 1, title: 'DB yavaş', severity: 'HIGH', status: 'RESOLVED' }, { id: 2, title: 'API | kesik', severity: 'LOW' }]
    const md = factsToMarkdown('incidents', rows, t, 'W47 — olaylar')
    expect(md.split('\n')).toEqual([
      '**W47 — olaylar**', '',
      '| wr.facts.col.title | wr.facts.col.severity | wr.facts.col.status |',
      '| --- | --- | --- |',
      '| DB yavaş | inc.sevHIGH | inc.stRESOLVED |',
      '| API \\| kesik | inc.sevLOW |  |',
    ])
    expect(factsToMarkdown('incidents', [], t)).toBe('')
    expect(factsToMarkdown('bilinmeyen', rows, t)).toBe('')
  })

  it('factRowKey kimlik alanlarıyla, yoksa sıra; factSummary başlık yoksa "adsız"', () => {
    expect(factRowKey({ id: 4 }, 0, 'incidents')).toBe('k:4')
    expect(factRowKey({ window_id: 9, start: '2026-11-20T00:00:00' }, 1, 'maintenance')).toBe('k:9|2026-11-20T00:00:00')
    expect(factRowKey({}, 2, 'outages')).toBe('i:2')
    expect(factSummary('incidents', { severity: 'HIGH' }, t).title).toBe('wr.facts.untitled')
    expect(FACT_KINDS).toEqual(['incidents', 'outages', 'maintenance', 'renewals'])
  })
})

describe('weeklyJoin — StrictMode ikinci koşusu aynı isteği paylaşır', () => {
  const tick = () => new Promise((r) => setTimeout(r, 5))
  it('temizlikten hemen sonra aynı anahtar birleşir; farklı anahtar öncekini iptal eder; sonradan gelen yeni istek atar', async () => {
    const ref = { current: null }
    const signals = []
    const start = (signal) => { signals.push(signal); return Promise.resolve(signals.length) }
    const a = acquireRequest(ref, 'k1', start)
    releaseRequest(ref, a)                                  // StrictMode temizliği
    const b = acquireRequest(ref, 'k1', start)              // hemen yeniden koşu
    expect(b).toBe(a)
    expect(signals).toHaveLength(1)
    await tick()
    expect(signals[0].aborted).toBe(false)                  // birleşen istek iptal edilmedi
    expect(await b.promise).toBe(1)
    const c = acquireRequest(ref, 'k2', start)              // başka anahtar: önceki iptal, yeni istek
    expect(signals[0].aborted).toBe(true)
    expect(signals).toHaveLength(2)
    releaseRequest(ref, c)
    await tick()                                            // gerçek kapanış: iptal + ref temizlenir
    expect(signals[1].aborted).toBe(true)
    expect(ref.current).toBeNull()
    const d = acquireRequest(ref, 'k2', start)              // sonradan aynı anahtar: YENİ istek
    expect(d).not.toBe(c)
    expect(signals).toHaveLength(3)
  })
  it('başlatıcı atarsa ya da reddederse hata değer olarak döner', async () => {
    const ref = { current: null }
    const err = new Error('x')
    expect(await acquireRequest(ref, 'a', () => { throw err }).promise).toBe(err)
    expect(await acquireRequest(ref, 'b', () => Promise.reject(err)).promise).toBe(err)
  })
})
