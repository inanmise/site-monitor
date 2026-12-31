// Kuantum geçişi paket K-D (2026-12-24): yol haritası / risk kabulü / takım hızı / hatırlatma kuralları.
// Listeler ve sınırlar Java kaynağından okunur (sunucu ile istemci aynı kalır).
import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import {
  ROADMAP_MILESTONE_KEYS, TEAM_PACE_VERDICTS, PQC_EXCEPTION_REASON_MAX, PQC_EXCEPTION_MAX_YEARS,
  PQC_EXCEPTION_EXPIRING_SOON_DAYS, REMINDER_LEAD_DAYS,
  dayMs, addDays, addYears, daysBetween, istanbulToday, roadmapRows, milestoneTone, teamPaceOf, teamPaceTone,
  exceptionForm, exceptionProblems, exceptionBody, exceptionState, reminderPrefill, reminderOwner, canAcceptRisk,
  serverToday, exceptionOwnerState, exceptionOwnerText,
} from '../components/pqc/roadmap/pqcRoadmapModel.js'
import { toForm } from '../components/reminders/reminderModel.js'
import { effectiveTarget } from '../components/pqc/roadmap/PqcReminderButton.jsx'

const CRYPTO = 'service/crypto/'

function constValue(src, name) {
  const m = new RegExp(`static final String ${name} = "([^"]+)"`).exec(src)
  return m ? m[1] : null
}

describe('sunucu sözleşmesi', () => {
  it('kilometre taşı anahtarları PqcTimeline.MILESTONES sırasıyla aynı', () => {
    const src = readJavaMain(CRYPTO + 'PqcTimeline.java')
    const body = src.slice(src.indexOf('MILESTONES = List.of('), src.indexOf('public static final List<String> KEYS'))
    const names = [...body.matchAll(/new Milestone\((\w+),/g)].map((m) => constValue(src, m[1]))
    expect(names).toEqual(ROADMAP_MILESTONE_KEYS)
  })

  it('takım hızı kararları PqcTeamPace.VERDICTS ile aynı', () => {
    const src = readJavaMain(CRYPTO + 'PqcTeamPace.java')
    const m = /VERDICTS = List\.of\(([^)]+)\)/.exec(src)
    const names = m[1].split(',').map((s) => constValue(src, s.trim()))
    expect(names).toEqual(TEAM_PACE_VERDICTS)
  })

  it('istisna sınırları PqcExceptionService ile aynı', () => {
    const src = readJavaMain(CRYPTO + 'PqcExceptionService.java')
    const num = (n) => Number(new RegExp(`static final int ${n} = (\\d+);`).exec(src)[1])
    expect(num('REASON_MAX')).toBe(PQC_EXCEPTION_REASON_MAX)
    expect(num('MAX_YEARS')).toBe(PQC_EXCEPTION_MAX_YEARS)
    expect(num('EXPIRING_SOON_DAYS')).toBe(PQC_EXCEPTION_EXPIRING_SOON_DAYS)
  })
})

describe('gün yardımcıları', () => {
  it('gerçek gün denetimi ve aritmetik', () => {
    expect(dayMs('2026-02-31')).toBeNull()
    expect(dayMs('2026-12-31')).not.toBeNull()
    expect(addDays('2027-03-15', -30)).toBe('2027-02-13')
    expect(addYears('2028-02-29', 1)).toBe('2029-02-28')
    expect(daysBetween('2026-12-31', '2027-01-01')).toBe(1)
    expect(daysBetween('x', '2027-01-01')).toBeNull()
  })

  it('sunucu günü varsa o, yoksa / bozuksa yerel İstanbul günü', () => {
    const now = Date.UTC(2026, 11, 31, 22, 30)   // İstanbul'da 1 Ocak 2027
    expect(serverToday('2026-12-31', now)).toBe('2026-12-31')
    expect(serverToday(null, now)).toBe('2027-01-01')
    expect(serverToday('31.12.2026', now)).toBe('2027-01-01')
    expect(serverToday('2026-02-31', now)).toBe('2027-01-01')
    expect(serverToday(20261231, now)).toBe('2027-01-01')
  })

  it('İstanbul günü UTC+3', () => {
    expect(istanbulToday(Date.UTC(2026, 11, 31, 21, 30))).toBe('2027-01-01')
    expect(istanbulToday(Date.UTC(2026, 11, 31, 20, 59))).toBe('2026-12-31')
  })
})

describe('yol haritası satırları', () => {
  const timeline = {
    milestones: [
      { key: 'CHROME_P256_CA', date: '2027-03-15', precision: 'DAY', in_force: false, days_left: 74,
        source_url: 'https://example.com/a', count: 3, unknown: 1, accepted: 2, considered: 10 },
      { key: 'EU_CRITICAL_2030', date: '2030-12-31', precision: 'YEAR_END', in_force: false, days_left: 1460,
        source_url: 'javascript:alert(1)', count: null, unknown: null, considered: null },
      { key: 'NEW_FUTURE_KEY', date: '2031-01-01' },
      { key: 'LIFETIME_200', date: 'bozuk' },
    ],
  }

  it('bilinmeyen anahtar ve geçersiz gün atlanır, sayı yoksa null (asla 0)', () => {
    const rows = roadmapRows(timeline)
    expect(rows.map((r) => r.key)).toEqual(['CHROME_P256_CA', 'EU_CRITICAL_2030'])
    expect(rows[0]).toMatchObject({ count: 3, unknown: 1, accepted: 2, considered: 10, yearEnd: false })
    expect(rows[1]).toMatchObject({ count: null, unknown: null, yearEnd: true, sourceUrl: null })
    expect(roadmapRows({})).toBeNull()
    expect(roadmapRows(null)).toBeNull()
  })

  it('ton: bilinmeyen gri, yakın + etkilenen tehlike, ölçülemeyen varken temiz değil', () => {
    expect(milestoneTone({ count: null })).toBe('unknown')
    expect(milestoneTone({ count: 2, daysLeft: 40 })).toBe('danger')
    expect(milestoneTone({ count: 2, daysLeft: 400 })).toBe('warning')
    expect(milestoneTone({ count: 2, inForce: true })).toBe('danger')
    expect(milestoneTone({ count: 0, unknown: 3, considered: 5 })).toBe('partial')
    expect(milestoneTone({ count: 0, unknown: null })).toBe('unknown')
    expect(milestoneTone({ count: 0, unknown: 0, considered: 0 })).toBe('unknown')
    expect(milestoneTone({ count: 0, unknown: 0, considered: 7 })).toBe('clear')
    expect(milestoneTone({ count: 0, unknown: 0, lifetime: true })).toBe('clear')
  })
})

describe('takım hızı', () => {
  it('doğruluk tablosu', () => {
    const pace = { status: 'ok', teams: { 3: { verdict: 'behind', current: 4, required_weekly: 1.5 }, none: { verdict: 'garip' } } }
    expect(teamPaceOf(pace, 3)).toMatchObject({ verdict: 'behind', current: 4, requiredWeekly: 1.5 })
    expect(teamPaceOf(pace, null).verdict).toBe('unknown')
    expect(teamPaceOf(pace, 9)).toBeNull()
    expect(teamPaceOf({ status: 'unavailable' }, 3)).toEqual({ verdict: 'unknown', unavailable: true })
    expect(teamPaceOf(undefined, 3)).toBeNull()
  })

  it('yalnız yetişiyor / tamam yeşil; bilinmeyen ve veri toplanıyor nötr', () => {
    expect(teamPaceTone('on_track')).toBe('success')
    expect(teamPaceTone('done')).toBe('success')
    expect(teamPaceTone('behind')).toBe('warning')
    for (const v of ['zero_unknown', 'unknown', 'collecting', 'passed', undefined]) expect(teamPaceTone(v)).toBe('neutral')
  })
})

describe('risk kabulü formu', () => {
  const today = '2026-12-31'

  it('yeni kayıtta üç alan zorunlu, gün kuralları', () => {
    const p = exceptionProblems(exceptionForm(null), null, today)
    expect(p).toEqual({ reason: 'required', owner_user_id: 'required', end_date: 'required' })
    const base = { reason: 'x', owner_user_id: 'u1' }
    expect(exceptionProblems({ ...base, end_date: '2026-12-30' }, null, today).end_date).toBe('past')
    expect(exceptionProblems({ ...base, end_date: '2029-01-01' }, null, today).end_date).toBe('tooFar')
    expect(exceptionProblems({ ...base, end_date: '2028-12-31' }, null, today)).toEqual({})
    expect(exceptionProblems({ ...base, end_date: '2027-02-30' }, null, today).end_date).toBe('invalid')
    expect(exceptionProblems({ ...base, reason: 'a'.repeat(501), end_date: '2027-06-01' }, null, today).reason).toBe('tooLong')
  })

  it('düzenlemede yalnız değişen alan denetlenir; gövde yalnız değişen + version', () => {
    const stored = { reason: 'eski', owner_user_id: 'u1', end_date: '2026-01-01', version: 4 }
    const form = { ...exceptionForm(stored), reason: 'yeni gerekçe' }
    expect(exceptionProblems(form, stored, today)).toEqual({})
    expect(exceptionBody(form, stored)).toEqual({ reason: 'yeni gerekçe', version: 4 })
    expect(exceptionBody(exceptionForm(stored), stored)).toBeNull()
  })

  it('durum: süresi dolmuş / yakında / etkin / bilinmiyor', () => {
    expect(exceptionState({ expired: true }, today)).toBe('expired')
    expect(exceptionState({ days_left: 10 }, today)).toBe('soon')
    expect(exceptionState({ days_left: 90 }, today)).toBe('active')
    expect(exceptionState({ end_date: '2026-12-01' }, today)).toBe('expired')
    expect(exceptionState({}, null)).toBe('unknown')
  })

  it('sorumlu: gizli (paylaşım / 7/24), atanmamış, silinmiş, pasif, adı okunamayan', () => {
    const t = (k) => k
    expect(exceptionOwnerState({ people_hidden: true, owner_name: null })).toEqual({ kind: 'hidden', status: null })
    expect(exceptionOwnerText({ people_hidden: true }, t)).toBe('pqx.f.ownerHidden')
    expect(exceptionOwnerState({ owner_assigned: false, owner_name: null, owner_active: null }).kind).toBe('none')
    expect(exceptionOwnerText({ owner_assigned: false }, t)).toBe('pqx.f.ownerNone')
    // kapsam dışı okuyana owner_user_id null döner — açık alan olmadan "atanmamış" sayılmaz
    expect(exceptionOwnerState({ owner_user_id: null, owner_name: 'Ad' }).kind).toBe('named')
    expect(exceptionOwnerText({ owner_assigned: true, owner_name: null, owner_deleted: true }, t))
      .toBe('pqx.f.ownerUnnamed · pqx.f.ownerDeleted')
    expect(exceptionOwnerText({ owner_assigned: true, owner_name: 'Ad', owner_active: false }, t))
      .toBe('Ad · pqx.f.ownerInactive')
    expect(exceptionOwnerText({ owner_assigned: true, owner_name: 'Ad', owner_active: true }, t)).toBe('Ad')
    expect(exceptionOwnerState(null)).toEqual({ kind: 'unnamed', status: null })
  })

  it('kabul düğmesi: genel yönetici her yerde, aksi hâlde kendi takımı (paylaşım değil)', () => {
    expect(canAcceptRisk(null, [], true)).toBe(true)
    expect(canAcceptRisk(null, [{ id: 1 }])).toBe(false)
    expect(canAcceptRisk(1, [{ id: 1 }])).toBe(true)
    expect(canAcceptRisk(1, [{ id: 1, grant: true }])).toBe(false)
    expect(canAcceptRisk(5, null, false, [5])).toBe(true)
    expect(canAcceptRisk(5, null)).toBe(false)
  })
})

describe('hatırlatma ön dolgusu', () => {
  it('bitiş = hedef − 30 gün, bağlantı sertifika penceresi', () => {
    const p = reminderPrefill({ domain: 'a.example.com', title: 'a.example.com — P-256 CA geçişi', targetDate: '2027-03-15',
      today: '2026-12-31', origin: 'https://sm.local/' })
    expect(REMINDER_LEAD_DAYS).toBe(30)
    expect(p.due_date).toBe('2027-02-13')
    expect(p.url).toBe('https://sm.local/?tab=dashboard&domain=a.example.com&open=cert')
    expect(p.title).toBe('a.example.com — P-256 CA geçişi')
  })

  it('hedef okunamazsa Chrome günü; geçmişte kalan gün bugüne çekilir; kötü origin bağlantı vermez', () => {
    expect(reminderPrefill({ domain: 'x', title: 't', targetDate: null, today: '2026-12-31' }).due_date).toBe('2027-02-13')
    expect(reminderPrefill({ domain: 'x', title: 't', targetDate: '2027-01-10', today: '2026-12-31' }).due_date).toBe('2026-12-31')
    expect(reminderPrefill({ domain: 'x', title: 't', targetDate: '2027-03-15', today: '2026-12-31', origin: 'javascript:x' }).url).toBe('')
  })

  it('sahip: kaydın yazılabilir takımı > kişisel > yok (başka takıma asla düşmez)', () => {
    const teams = [{ id: 1, can_write: true }, { id: 2, can_write: false }]
    expect(reminderOwner(1, teams, true)).toEqual({ owner_type: 'TEAM', team_id: 1 })
    expect(reminderOwner(2, teams, true)).toEqual({ owner_type: 'USER', team_id: null })
    expect(reminderOwner(2, teams, false)).toBeNull()
    expect(reminderOwner(null, teams, false)).toBeNull()
    expect(reminderOwner(9, teams, false)).toBeNull()
    expect(reminderOwner(2, [{ id: 2, can_write: false }], false)).toBeNull()
  })

  it('etkin hedef yanıtı: yalnız başarılı ve geçerli gün', () => {
    expect(effectiveTarget({ success: true, data: { target_date: '2026-12-31' } })).toBe('2026-12-31')
    expect(effectiveTarget({ success: false })).toBeNull()
    expect(effectiveTarget({ success: true, data: { target_date: '31.12.2026' } })).toBeNull()
  })

  it('hatırlatma formu yalnız yeni kayıtta ön dolguyu alır', () => {
    const prefill = { title: 'A — P-256', notes: 'n', url: 'https://x/?tab=dashboard', due_date: '2027-02-13' }
    const f = toForm(null, { owner_type: 'TEAM', team_id: 3, prefill })
    expect(f).toMatchObject({ owner_type: 'TEAM', team_id: '3', title: 'A — P-256', notes: 'n', url: 'https://x/?tab=dashboard', all_day: true })
    expect(f.due_at).toContain('2027-02-13')
    const edit = toForm({ id: 9, title: 'Eski', due_date: '2027-01-01' }, { prefill })
    expect(edit.title).toBe('Eski')
  })
})
