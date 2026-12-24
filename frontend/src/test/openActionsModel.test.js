import { describe, it, expect } from 'vitest'
import { TR } from '../i18n/tr.js'
import {
  OA_MONTHS, OA_DEFAULT_MONTHS, OA_THRESHOLDS, OA_DEFAULT_THRESHOLD, OA_MAX_TEAM_SERIES, OTHER_KEY, NO_TEAM_KEY,
  UNKNOWN_DIRECTORATE, ALL_TEAMS, parseOaMonths, parseOaThreshold, parseOaTeam, oaRequestParams, foldTeams,
  normalizeOpenSeries, openChartRows, isLonePoint, sampleRows, maxOf, barPct, closeTimeRows, roundDays, dayText, shortDay,
  seriesKey, teamColor, teamLabelOf, itemTeamText, itemDirectorateText, classifyOpenSeries, OA_OTHER_COLOR, OA_TEAM_COLORS,
} from '../components/incidenthistory/postmortem/openActionsModel.js'

/**
 * Açık aksiyon maddeleri analizi — saf görünüm modeli (2026-12-24). Sunucu sözleşmesi
 * IncidentActionOpenSeriesService'in gerçek yanıt biçimi; bilinmeyen değer ASLA 0 olmaz.
 */
const t = (k, ...a) => { let s = TR[k] ?? k; a.forEach((v, i) => { s = s.split(`{${i}}`).join(String(v)) }); return s }

const body = (over = {}) => ({
  months: 3, from: '2026-10-01', to: '2026-10-03', days: ['2026-10-01', '2026-10-02', '2026-10-03'],
  open: [4, 5, 6], open_now: 6,
  teams: [
    { key: '7', team_id: 7, team_name: 'Dijital Kanallar ve Mobil Bankacılık Uygulama Geliştirme', open: [3, 3, 4], open_now: 4 },
    { key: 'none', team_id: null, team_name: null, open: [1, 2, 2], open_now: 2 },
  ],
  teams_total: 2, teams_folded: 0,
  close_time: {
    months: [{ month: '2026-08', resolved: 0, mean_days: null, median_days: null }, { month: '2026-09', resolved: 3, mean_days: 12.345, median_days: 10 }],
    overall: { resolved: 3, mean_days: 12.3, median_days: 10 }, teams: [{ key: '7', team_id: 7, team_name: 'A', resolved: 3, mean_days: 12, median_days: 10 }],
    teams_total: 1, unknown_duration: 2,
  },
  over: {
    threshold: 50, count_total: 3,
    by_directorate: [
      { key: '11', name: 'Dijital Kanallar Müdürlüğü', count: 2, mean_age_days: 70.5, max_age_days: 90, oldest_created_at: '2026-07-01T10:00:00Z', teams: ['Dijital'], teams_total: 1 },
      { key: 'unknown', name: null, count: 1, mean_age_days: 55, max_age_days: 55, teams: [], teams_total: 0 },
    ],
    items: [
      { action_id: 1, title: 'Sertifika yenileme süreci', status: 'OPEN', due_date: '2026-09-01', overdue: true, age_days: 90, created_at: '2026-07-01T10:00:00Z', incident_id: 42, incident_title: 'Kesinti', incident_occurred_at: '2026-06-30T08:00:00Z', team_id: 7, team_name: 'Dijital', directorate_key: '11', directorate_name: 'Dijital Kanallar Müdürlüğü' },
      { action_id: 2, title: 'İzleme ekle', status: 'IN_PROGRESS', overdue: false, age_days: 55, team_id: null, team_name: null, directorate_key: 'unknown', directorate_name: null },
    ],
    items_total: 3, truncated: false,
  },
  rows_read: 120, capped: false, estimated_end: 0, undated: 1,
  ...over,
})

describe('süzgeç değerleri', () => {
  it('ay ve eşik yalnız izinli değerler; varsayılan 6 ay / 50 gün', () => {
    expect(OA_MONTHS).toEqual([3, 6, 12])
    expect(OA_THRESHOLDS).toEqual([30, 50, 90])
    expect(parseOaMonths('12')).toBe(12)
    expect(parseOaMonths('7')).toBe(OA_DEFAULT_MONTHS)
    expect(parseOaMonths(null)).toBe(6)
    expect(parseOaThreshold(90)).toBe(90)
    expect(parseOaThreshold('45')).toBe(OA_DEFAULT_THRESHOLD)
  })
  it('kapsam: all | none | pozitif kimlik; geri kalan all', () => {
    expect(parseOaTeam('')).toBe(ALL_TEAMS)
    expect(parseOaTeam('ALL')).toBe(ALL_TEAMS)
    expect(parseOaTeam('None')).toBe(NO_TEAM_KEY)
    expect(parseOaTeam('17')).toBe('17')
    expect(parseOaTeam('0')).toBe(ALL_TEAMS)
    expect(parseOaTeam('-3')).toBe(ALL_TEAMS)
    expect(parseOaTeam('7 OR 1=1')).toBe(ALL_TEAMS)
    expect(oaRequestParams({ months: '12', team: '5', threshold: '30' })).toEqual({ months: 12, team: '5', days_over: 30 })
    expect(oaRequestParams()).toEqual({ months: 6, team: 'all', days_over: 50 })
  })
})

describe('normalizeOpenSeries', () => {
  it('tanınmayan gövde → null', () => {
    expect(normalizeOpenSeries(null)).toBeNull()
    expect(normalizeOpenSeries([])).toBeNull()
    expect(normalizeOpenSeries({ open: [] })).toBeNull()
  })
  it('gerçek sözleşmeyi okur', () => {
    const v = normalizeOpenSeries(body())
    expect(v.days).toHaveLength(3)
    expect(v.open).toEqual([4, 5, 6])
    expect(v.openNow).toBe(6)
    expect(v.teams.map((x) => x.key)).toEqual(['7', NO_TEAM_KEY])
    expect(v.teams[1].isNoTeam).toBe(true)
    expect(v.closeTime.months[0]).toEqual({ month: '2026-08', resolved: 0, mean: null, median: null })
    expect(v.closeTime.unknownDuration).toBe(2)
    expect(v.over.byDirectorate[1].unknown).toBe(true)
    expect(v.over.byDirectorate[0].teamsTotal).toBe(1)
    expect(v.over.items[0]).toMatchObject({ actionId: 1, overdue: true, ageDays: 90, incidentId: 42, directorateUnknown: false, directorateUnread: false })
    expect(v.over.items[1]).toMatchObject({ directorateUnknown: true, directorateUnread: false, teamId: null })
    expect(v.undated).toBe(1)
    expect(v.teamNamesUnreadable).toBe(false)
  })
  it('sayı olmayan gün değeri null kalır (0 DEĞİL); eksik dizi null ile dolar', () => {
    const v = normalizeOpenSeries(body({ open: [4, 'x'] }))
    expect(v.open).toEqual([4, null, null])
    expect(v.openNow).toBe(6)
    expect(normalizeOpenSeries(body({ open_now: undefined })).openNow).toBeNull()
  })
  it('müdürlükler okunamadı → liste null, maddelerin müdürlüğü "bilinmiyor"', () => {
    const v = normalizeOpenSeries(body({ over: { ...body().over, by_directorate: null, directorates_unreadable: true,
      items: [{ action_id: 3, title: 'x', directorate_key: null, directorate_name: null }] } }))
    expect(v.over.byDirectorate).toBeNull()
    expect(v.over.directoratesUnreadable).toBe(true)
    expect(v.over.items[0]).toMatchObject({ directorateUnread: true })
    expect(itemDirectorateText(v.over.items[0], t)).toBe(TR['oa.unknown'])
  })
  it('kapanma süresi ve eşik bloğu yoksa null (bilinmiyor)', () => {
    const v = normalizeOpenSeries(body({ close_time: null, over: null }))
    expect(v.closeTime).toBeNull()
    expect(v.over).toBeNull()
    expect(closeTimeRows(v)).toEqual([])
  })
})

describe('takım katlama', () => {
  const row = (i, open, openNow = open.at(-1)) => ({ key: String(i), teamId: i, teamName: `T${i}`, open, openNow, folded: 0, isOther: false, isNoTeam: false })
  it(`en çok ${OA_MAX_TEAM_SERIES} ayrı seri + Diğer; Diğer katlananları toplar`, () => {
    const rows = Array.from({ length: 10 }, (_, i) => row(i + 1, [1, 2]))
    const f = foldTeams(rows)
    expect(f).toHaveLength(9)
    expect(f.at(-1)).toMatchObject({ key: OTHER_KEY, isOther: true, folded: 2, open: [2, 4], openNow: 4 })
  })
  it('sunucunun Diğer satırı korunur ve katlananlarla toplanır', () => {
    const other = { key: OTHER_KEY, teamId: null, teamName: null, open: [5, 5], openNow: 5, folded: 4, isOther: true, isNoTeam: false }
    const rows = [...Array.from({ length: 9 }, (_, i) => row(i + 1, [1, 1])), other]
    const f = foldTeams(rows)
    expect(f).toHaveLength(9)
    expect(f.at(-1)).toMatchObject({ folded: 5, open: [6, 6], openNow: 6 })
  })
  it('bir gün bilinmiyorsa Diğer toplamı da bilinmiyor', () => {
    const rows = [...Array.from({ length: 8 }, (_, i) => row(i + 1, [1, 1])), row(9, [null, 1], null)]
    const f = foldTeams(rows)
    expect(f.at(-1).open).toEqual([null, 1])
    expect(f.at(-1).openNow).toBeNull()
  })
  it('sekiz ve altı dokunulmaz', () => {
    const rows = Array.from({ length: 3 }, (_, i) => row(i + 1, [1]))
    expect(foldTeams(rows)).toEqual(rows)
    expect(foldTeams(null)).toEqual([])
  })
  it('sunucunun Diğer satırındaki `teams` sayısı okunur', () => {
    const v = normalizeOpenSeries(body({ teams: [{ key: 'other', open: [1, 1, 1], open_now: 1, teams: 6 }] }))
    expect(v.teams[0]).toMatchObject({ isOther: true, folded: 6 })
    expect(teamLabelOf(v.teams[0], t)).toBe(t('oa.otherTeams', 6))
  })
})

describe('grafik yardımcıları', () => {
  it('openChartRows: toplam + (istenirse) takım serileri; boş değer null', () => {
    const v = normalizeOpenSeries(body({ open: [4, null, 6] }))
    const plain = openChartRows(v)
    expect(plain[1]).toEqual({ day: '2026-10-02', total: null })
    const withTeams = openChartRows(v, { withTeams: true })
    expect(withTeams[0]).toEqual({ day: '2026-10-01', total: 4, [seriesKey(0)]: 3, [seriesKey(1)]: 1 })
    expect(openChartRows(null)).toEqual([])
  })
  it('isLonePoint: iki komşusu boş değer nokta', () => {
    const rows = [{ v: null }, { v: 3 }, { v: null }, { v: 1 }, { v: 2 }]
    expect(isLonePoint(rows, 1, 'v')).toBe(true)
    expect(isLonePoint(rows, 3, 'v')).toBe(false)
    expect(isLonePoint(rows, 0, 'v')).toBe(false)
    expect(isLonePoint([{ v: 5 }], 0, 'v')).toBe(true)
  })
  it('sampleRows: ilk ve son korunur, en çok N', () => {
    const rows = Array.from({ length: 200 }, (_, i) => i)
    const s = sampleRows(rows, 31)
    expect(s.length).toBeLessThanOrEqual(31)
    expect(s[0]).toBe(0)
    expect(s.at(-1)).toBe(199)
    expect(sampleRows([1, 2], 31)).toEqual([1, 2])
  })
  it('maxOf / barPct: bilinmeyen null; sıfır sıfır', () => {
    expect(maxOf([{ a: 3 }, { a: null }, { a: 7 }], (r) => r.a)).toBe(7)
    expect(barPct(5, 10)).toBe(50)
    expect(barPct(0, 0)).toBe(0)
    expect(barPct(null, 10)).toBeNull()
    expect(barPct(20, 10)).toBe(100)
  })
  it('roundDays / dayText / shortDay saat diliminden bağımsız', () => {
    expect(roundDays(12.345)).toBe(12.3)
    expect(roundDays(null)).toBeNull()
    expect(dayText('2026-11-05', 'tr-TR')).toBe('05.11.2026')
    expect(dayText(null)).toBeNull()
    expect(dayText('bozuk')).toBe('bozuk')
    expect(shortDay('2026-11-05', 'en-GB')).toMatch(/5 Nov/)
  })
  it('takım renkleri durum rengi değil; Diğer nötr', () => {
    expect(OA_TEAM_COLORS.join(' ')).not.toMatch(/chart-2|chart-3|chart-4/)
    expect(teamColor({ isOther: true }, 0)).toBe(OA_OTHER_COLOR)
    expect(teamColor({}, 9)).toBe(OA_TEAM_COLORS[1])
  })
})

describe('metinler', () => {
  it('takım adı yoksa ne olduğu söylenir (kimlik değil)', () => {
    expect(teamLabelOf({ isNoTeam: true }, t)).toBe(TR['oa.noTeam'])
    expect(teamLabelOf({ teamId: 9 }, t)).toBe(TR['oa.teamUnnamed'])
    expect(teamLabelOf({ isOther: true, folded: null }, t)).toBe(TR['oa.otherTeamsPlain'])
    expect(itemTeamText({ teamName: 'Mobil' }, t)).toBe('Mobil')
    expect(itemTeamText({ teamId: null }, t)).toBe(TR['oa.noTeam'])
    expect(itemTeamText({ teamId: 4 }, t)).toBe(TR['oa.teamUnnamed'])
  })
  it('müdürlüğü belirsiz madde "Müdürlüğü belirsiz"', () => {
    expect(itemDirectorateText({ directorateUnknown: true }, t)).toBe(TR['oa.dirUnknown'])
    expect(itemDirectorateText({ directorateName: 'Ödeme Sistemleri Müdürlüğü' }, t)).toBe('Ödeme Sistemleri Müdürlüğü')
    expect(UNKNOWN_DIRECTORATE).toBe('unknown')
  })
})

describe('classifyOpenSeries', () => {
  it('başarılı + tanınan gövde ok; tanınmayan gövde okunamadı', () => {
    expect(classifyOpenSeries({ success: true, data: body() }).status).toBe('ok')
    expect(classifyOpenSeries({ success: true, data: [] }).status).toBe('failed')
  })
  it('403 yetki yok; 404 / 405 / eski yol eşlemesi bu sürümde yok', () => {
    expect(classifyOpenSeries({ success: false, status: 403, error: 'x' }).status).toBe('forbidden')
    expect(classifyOpenSeries({ success: false, status: 404 }).status).toBe('unsupported')
    expect(classifyOpenSeries({ success: false, status: 405 }).status).toBe('unsupported')
    expect(classifyOpenSeries({ success: false, status: 400, code: 'INVALID_PARAMETER' }).status).toBe('unsupported')
  })
  it('doğrulama hatası, 5xx, ağ, 401 (null) okunamadı; iptal yok sayılır', () => {
    expect(classifyOpenSeries({ success: false, status: 400, code: 'VALIDATION_FAILED', error: 'bad' })).toEqual({ status: 'failed', view: null, error: 'bad' })
    expect(classifyOpenSeries({ success: false, status: 503 }).status).toBe('failed')
    expect(classifyOpenSeries({ success: false, status: 0, code: 'NETWORK_ERROR' }).status).toBe('failed')
    expect(classifyOpenSeries(null).status).toBe('failed')
    expect(classifyOpenSeries({ success: false, status: 0, code: 'REQUEST_ABORTED' })).toBeNull()
  })
  it('durum ve kod errorInfo\'dan da okunur', () => {
    const r = { success: false }
    Object.defineProperty(r, 'errorInfo', { value: { status: 405, code: null }, enumerable: false })
    expect(classifyOpenSeries(r).status).toBe('unsupported')
  })
})
