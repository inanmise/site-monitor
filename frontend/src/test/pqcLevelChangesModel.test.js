import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import {
  LC_DEFAULT_DAYS, LC_KINDS, LC_MAIL_CODES, LC_MAX_DAYS, LC_ROW_CODES, changeTime, isLevel, kindOf, levelText, levelTone,
  normalizeDomain, normalizeKind, notifyTone, notifyView, parseList, rowCodeOf, teamNotifyText, teamsText,
} from '../components/pqc/levelChanges/levelChangesModel.js'
import { PQC_LEVELS, PQC_TONE } from '../components/pqc/pqcModel.js'
import { localizeSummary, pqcLevelSummary } from '../components/activity/activityModel.js'

/**
 * Kuantum seviye değişiklikleri geçmişi modeli (2026-12-24). Tür / bildirim kodu listeleri Java kaynağıyla birebir aynı;
 * her kodun TR + EN metni var; bilinmeyen hiçbir şey yeşil değil.
 */
const CRYPTO = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/crypto')
const read = (f) => fs.readFileSync(path.join(CRYPTO, f), 'utf8')
const listOf = (src, name) => {
  const m = src.match(new RegExp(`List<String> ${name} = List\\.of\\(([^)]*)\\)`))
  expect(m, name).toBeTruthy()
  return m[1].split(',').map((s) => s.trim()).filter(Boolean)
}
const constOf = (src, id) => {
  const m = src.match(new RegExp(`String ${id} = "([A-Z0-9_]+)"`))
  expect(m, id).toBeTruthy()
  return m[1]
}
const intOf = (src, id) => Number(src.match(new RegExp(`int ${id} = ([0-9_]+);`))[1].replace(/_/g, ''))

const fmt = (dict) => (k, ...a) => {
  const v = dict[k]
  if (v == null) return `«${k}»`
  return v.replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)]))
}
const tTr = fmt(TR)
const tEn = fmt(EN)

describe('levelChangesModel ↔ Java', () => {
  it('tür listesi PqcLevelChangeService.KINDS ile aynı', () => {
    const src = read('PqcLevelChangeService.java')
    expect(listOf(src, 'KINDS').map((s) => s.replace(/"/g, ''))).toEqual(LC_KINDS)
    expect(intOf(src, 'DEFAULT_DAYS')).toBe(LC_DEFAULT_DAYS)
    expect(intOf(src, 'MAX_DAYS')).toBe(LC_MAX_DAYS)
  })

  it('satır ve e-posta kodları PqcNotifyDetail ile aynı sırada', () => {
    const src = read('PqcNotifyDetail.java')
    expect(listOf(src, 'ROW_CODES').map((id) => constOf(src, id))).toEqual(LC_ROW_CODES)
    expect([...listOf(src, 'MAIL_CODES').map((id) => constOf(src, id)), constOf(src, 'MAIL_OTHER')]).toEqual(LC_MAIL_CODES)
  })

  it('her dinamik anahtarın TR + EN metni var (sayılı kodlarda .one da)', () => {
    const keys = [
      ...LC_ROW_CODES.map((c) => `pqp.lc.row.${c}`),
      ...LC_MAIL_CODES.map((c) => `pqp.lc.mail.${c}`),
      'pqp.lc.mail.MEMBERS.one', 'pqp.lc.mail.MEMBERS_QUEUED.one',
      'pqp.lc.push', 'pqp.lc.push.one', 'pqp.lc.pushNone',
      ...LC_KINDS.map((k) => `pqp.lc.kind.${k}`),
      ...PQC_LEVELS.map((l) => `pqc.short.${l}`),
      'act.ac.PQC_LEVEL_REGRESSED', 'act.ac.PQC_LEVEL_IMPROVED', 'act.pqcLevel',
    ]
    for (const k of keys) {
      expect(TR[k], `TR ${k}`).toBeTruthy()
      expect(EN[k], `EN ${k}`).toBeTruthy()
    }
  })

  it('kesik sayım metni sunucunun sayım tavanını söyler', () => {
    const cap = intOf(read('PqcLevelChangeService.java'), 'COUNT_CAP')
    expect(TR['pqp.lc.truncated']).toContain(cap.toLocaleString('tr-TR'))
    expect(EN['pqp.lc.truncated']).toContain(cap.toLocaleString('en-US'))
  })
})

describe('levelChangesModel kuralları', () => {
  it('tür ve alan adı normalleşir', () => {
    expect(normalizeKind('regress')).toBe('regress')
    expect(normalizeKind('REGRESS')).toBe('all')
    expect(normalizeKind(null)).toBe('all')
    expect(normalizeDomain('  a.example.com ')).toBe('a.example.com')
    expect(normalizeDomain('   ')).toBe('')
    expect(normalizeDomain('x'.repeat(256))).toBe('')
    expect(normalizeDomain(42)).toBe('')
  })

  it('seviye metni / tonu: bilinmeyen ham kod basmaz, yalnız READY yeşil', () => {
    expect(levelText(tTr, 'READY')).toBe(TR['pqc.short.READY'])
    expect(levelText(tTr, 'BOGUS')).toBe(TR['pqp.lc.levelUnknown'])
    expect(levelText(tTr, null)).toBe(TR['pqp.lc.levelUnknown'])
    expect(isLevel('RISK')).toBe(true)
    expect(isLevel('READYX')).toBe(false)
    const green = PQC_LEVELS.filter((l) => /success/.test(levelTone(l)))
    expect(green).toEqual(['READY'])
    expect(levelTone('BOGUS')).toBe(PQC_TONE.UNKNOWN)
    expect(levelTone(undefined)).not.toMatch(/success/)
  })

  it('tür yalnız REGRESS / IMPROVE', () => {
    expect(kindOf({ kind: 'REGRESS' })).toBe('REGRESS')
    expect(kindOf({ kind: 'IMPROVE' })).toBe('IMPROVE')
    expect(kindOf({ kind: 'improve' })).toBeNull()
    expect(kindOf(null)).toBeNull()
  })

  it('bildirim tonu: yalnız SENT başarılı, bilinmeyen nötr', () => {
    expect(notifyTone('SENT')).toBe('ok')
    expect(notifyTone('FAILED')).toBe('bad')
    for (const c of ['PARTIAL', 'RESULT_UNKNOWN', 'NO_RECIPIENT', 'NO_TEAM']) expect(notifyTone(c)).toBe('warn')
    for (const c of ['NOT_NOTIFIED', 'NOTICES_OFF', 'PENDING', 'SENDING', 'SKIPPED', 'OTHER', 'BOGUS']) {
      expect(notifyTone(c)).toBe('neutral')
    }
    const ok = LC_ROW_CODES.filter((c) => notifyTone(c) === 'ok')
    expect(ok).toEqual(['SENT'])
    expect(rowCodeOf({ code: 'WHATEVER' })).toBe('OTHER')
    expect(rowCodeOf(null)).toBe('OTHER')
  })

  it('takım bildirim cümlesi: üyeye giden e-posta sayıyla, push sayısı, bilinmeyen kod genel metin', () => {
    expect(teamNotifyText(tTr, { mail: 'MEMBERS', members: 3, push: 3 }))
      .toBe(`${tTr('pqp.lc.mail.MEMBERS', 3)} · ${tTr('pqp.lc.push', 3)}`)
    expect(teamNotifyText(tTr, { mail: 'MEMBERS', members: 1, push: 1 }))
      .toBe(`${TR['pqp.lc.mail.MEMBERS.one']} · ${TR['pqp.lc.push.one']}`)
    expect(teamNotifyText(tEn, { mail: 'TEAM', members: 0, push: 0 }))
      .toBe(`${EN['pqp.lc.mail.TEAM']} · ${EN['pqp.lc.pushNone']}`)
    expect(teamNotifyText(tTr, { mail: 'NEW_CODE', members: 0, push: -2 }))
      .toBe(`${TR['pqp.lc.mail.OTHER']} · ${TR['pqp.lc.pushNone']}`)
  })

  it('notifyView: takım satırları yalnız kodlu ayrıntıda; eski satır yalnız satır kodu', () => {
    const v = notifyView(tTr, {
      code: 'SENT', detailed: true,
      teams: [{ team_id: 7, team_name: 'Kanal', mail: 'TEAM', members: 0, push: 2 }, { team_id: null, mail: 'NO_RECIPIENT' }],
    })
    expect(v.code).toBe('SENT')
    expect(v.tone).toBe('ok')
    expect(v.text).toBe(TR['pqp.lc.row.SENT'])
    expect(v.teams).toHaveLength(2)
    expect(v.teams[0].name).toBe('Kanal')
    expect(v.teams[1].name).toBe(TR['pqp.teamNone'])
    const old = notifyView(tTr, { code: 'FAILED', detailed: false, teams: [{ team_id: 1, mail: 'TEAM' }] })
    expect(old.teams).toEqual([])
    expect(old.tone).toBe('bad')
    const none = notifyView(tTr, null)
    expect(none.code).toBe('OTHER')
    expect(none.tone).toBe('neutral')
  })

  it('takım metni SY · UG; adsız ve takımsız ayrı', () => {
    expect(teamsText(tTr, { team_id: 1, team_name: 'A', ug_team_id: 2, ug_team_name: 'B' })).toBe('A · B')
    expect(teamsText(tTr, { team_id: 1, team_name: 'A', ug_team_id: 1, ug_team_name: 'A' })).toBe('A')
    expect(teamsText(tTr, { team_id: 1 })).toBe(TR['pqp.teamUnnamed'])
    expect(teamsText(tTr, {})).toBe(TR['pqp.teamNone'])
  })

  it('zaman: İstanbul mutlak saati tarayıcı bölgesinden bağımsız, bozuk değer null', () => {
    const r = changeTime(tTr, '2026-12-01T09:30:00', 'tr', Date.parse('2026-12-01T10:30:00Z'))
    expect(r.abs).toMatch(/12:30/)
    expect(r.ago).toBeTruthy()
    expect(changeTime(tTr, 'bozuk', 'tr')).toEqual({ ago: null, abs: null })
  })

  it('parseList: başarı, eski pod, yetkisiz, biçimsiz yanıt', () => {
    const ok = parseList({ success: true, data: { rows: [{ id: 1 }, null], total: 5, truncated: true } })
    expect(ok).toEqual({ ok: true, rows: [{ id: 1 }], total: 5, truncated: true })
    expect(parseList({ success: true, data: { rows: [{ id: 1 }] } }).total).toBe(1)
    expect(parseList({ success: false, status: 404 })).toEqual({ ok: false, kind: 'unsupported' })
    expect(parseList({ success: false, errorInfo: { status: 405 } })).toEqual({ ok: false, kind: 'unsupported' })
    expect(parseList({ success: false, status: 403 })).toEqual({ ok: false, kind: 'forbidden' })
    expect(parseList({ success: false, status: 500 })).toEqual({ ok: false, kind: 'failed' })
    expect(parseList({ success: true, data: {} })).toEqual({ ok: false, kind: 'failed' })
    expect(parseList(null)).toEqual({ ok: false, kind: 'failed' })
  })
})

describe('Aktivite özeti — kuantum seviye değişikliği', () => {
  it('sunucu biçimi PQ A → B satırın dilinde', () => {
    const row = { action: 'PQC_LEVEL_IMPROVED' }
    expect(pqcLevelSummary(row, 'PQ RISK → READY', tTr)).toBe(tTr('act.pqcLevel', TR['pqc.short.RISK'], TR['pqc.short.READY']))
    expect(localizeSummary('PQ CRITICAL → RISK', tEn, { action: 'PQC_LEVEL_REGRESSED' }))
      .toBe(tEn('act.pqcLevel', EN['pqc.short.CRITICAL'], EN['pqc.short.RISK']))
  })

  it('tanınmayan seviye ham basılmaz; başka eylem ya da biçim dokunulmaz', () => {
    expect(pqcLevelSummary({ action: 'PQC_LEVEL_IMPROVED' }, 'PQ BOGUS → READY', tTr))
      .toBe(tTr('act.pqcLevel', TR['pqp.lc.levelUnknown'], TR['pqc.short.READY']))
    expect(pqcLevelSummary({ action: 'TLS_GRADE_DROPPED' }, 'PQ RISK → READY', tTr)).toBeNull()
    expect(pqcLevelSummary({ action: 'PQC_LEVEL_IMPROVED' }, 'serbest metin', tTr)).toBeNull()
    expect(localizeSummary('serbest metin', tTr, { action: 'PQC_LEVEL_IMPROVED' })).toBe('serbest metin')
  })
})
