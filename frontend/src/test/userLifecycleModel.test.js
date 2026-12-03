import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import {
  IMPACT_CATEGORIES, IMPACT_SECTIONS, impactTone, sortImpactItems, dayOf, impactItemText, summaryCodeLabels,
} from '../components/admin/userlife/impactModel.js'
import {
  PRIV_SECTIONS, PERSON_SECTIONS, rowMatches, visibleSections, permanentGrantCount, shortDay, privilegedSheetRows,
} from '../components/admin/userlife/privilegedModel.js'
import {
  AD_SYNC_STATUSES, AD_SYNC_REASONS, AD_DRIFT_FIELDS, adSyncRunTone, runSummaryKey, runSummaryCount, driftFieldLabel, formatRunTime,
} from '../components/admin/userlife/adSyncModel.js'
import { TEST_RESULT_CLASSES, stampTime } from '../components/admin/userlife/RecipientTestMail.jsx'
import { isPermanentWrite, summarize, filterGrants } from '../components/admin/access/teamAccessModel.js'

/**
 * Kişi yaşam döngüsü (Y2, 2026-12-03) — ön yüz kuralları + SUNUCU SÖZLEŞMESİ: kategori / bölüm / neden / alan / sonuç sınıfı
 * listeleri Java kaynağındaki TEK kaynakla aynı sırada; her kodun TR + EN metni var; bilinmeyen / okunamayan asla "yeşil".
 */

/** `NAME = List.of("a", "b", …)` → dizi. */
function javaList(src, name) {
  const i = src.indexOf(`${name} = List.of(`)
  if (i < 0) throw new Error(`${name} yok`)
  const body = src.slice(i, src.indexOf(');', i))
  return [...body.matchAll(/"([^"]+)"/g)].map((m) => m[1])
}

/** `static final String NAME = "x";` → x. */
function javaConst(src, name) {
  const m = src.match(new RegExp(`String ${name}\\s*=\\s*"([^"]+)"`))
  if (!m) throw new Error(`${name} yok`)
  return m[1]
}

const t = (k, ...a) => (a.length ? `${k}(${a.join('|')})` : k)

describe('sunucu sözleşmesi', () => {
  it('etki kategorileri ve bölümleri = UserImpactService', () => {
    const src = readJavaMain('service/userlife/UserImpactService.java')
    expect([...IMPACT_CATEGORIES]).toEqual(javaList(src, 'CATEGORIES'))
    expect([...IMPACT_SECTIONS]).toEqual(javaList(src, 'SECTIONS'))
  })

  it('ayrıcalıklı erişim bölümleri = PrivilegedAccessService.SECTIONS', () => {
    const src = readJavaMain('service/userlife/PrivilegedAccessService.java')
    expect([...PRIV_SECTIONS]).toEqual(javaList(src, 'SECTIONS'))
    expect(PERSON_SECTIONS).not.toContain('widened_roles')
    expect(PERSON_SECTIONS).not.toContain('write_grants')
  })

  it('AD eşitlemesi neden / alan / durum kodları = Java', () => {
    const rules = readJavaMain('service/adsync/AdAccountSyncRules.java')
    expect([...AD_SYNC_REASONS]).toEqual(['REASON_DISABLED', 'REASON_NOT_FOUND', 'REASON_EXPIRED'].map((n) => javaConst(rules, n)))
    const locks = readJavaMain('model/LdapFieldLocks.java')
    expect([...AD_DRIFT_FIELDS]).toEqual(['DISPLAY_NAME', 'EMAIL', 'PHONE', 'TITLE', 'DEPARTMENT'].map((n) => javaConst(locks, n)))
    const run = readJavaMain('model/AdAccountSyncRun.java')
    for (const s of AD_SYNC_STATUSES) expect(run).toContain(`"${s}"`)
  })

  it('test postası sonuç sınıfları = RecipientTestMailService.CLASSES', () => {
    const src = readJavaMain('service/userlife/RecipientTestMailService.java')
    expect([...TEST_RESULT_CLASSES]).toEqual(javaList(src, 'CLASSES'))
  })

  it('her kodun TR + EN metni var', () => {
    const keys = [
      ...IMPACT_CATEGORIES.flatMap((c) => [`uimp.short.${c}`, ...(c === 'EXEC_SUMMARY' ? ['uimp.cat.EXEC_SUMMARY.manager'] : []), `uimp.cat.${c}`]),
      ...IMPACT_SECTIONS.map((s) => `uimp.section.${s}`),
      ...PRIV_SECTIONS.flatMap((s) => [`priv.sec.${s}`, `priv.secDesc.${s}`]),
      ...AD_SYNC_REASONS.map((r) => `adsync.reason.${r}`),
      ...AD_DRIFT_FIELDS.map((f) => `adsync.field.${f}`),
      ...TEST_RESULT_CLASSES.map((c) => `rtest.cls.${c}`),
      'adsync.sum.none', 'adsync.sum.dry', 'adsync.sum.threshold', 'adsync.sum.done', 'adsync.sum.clean', 'adsync.sum.other',
      'uimp.level.WARNING', 'uimp.level.HIGH', 'uimp.level.CRITICAL', 'uimp.level.unknown',
    ]
    for (const k of keys) {
      expect(TR[k], `TR ${k}`).toBeTruthy()
      expect(EN[k], `EN ${k}`).toBeTruthy()
    }
  })

  it('ayar anahtarlarının etiketi ve yardımı var', () => {
    const src = readJavaMain('service/adsync/UserLifecycleSettings.java')
    for (const n of ['KEY_ENABLED', 'KEY_CRON', 'KEY_MAX_PCT', 'KEY_MAX_MIN', 'KEY_GRANT_NOTICE']) {
      const key = javaConst(src, n)
      for (const d of [TR, EN]) {
        expect(d[`general.lbl.${key}`], key).toBeTruthy()
        expect(d[`help.set.${key}`], key).toBeTruthy()
      }
    }
    expect(TR['general.grp.user-lifecycle']).toBeTruthy()
    expect(EN['general.grp.user-lifecycle']).toBeTruthy()
  })
})

describe('ayrılma etkisi', () => {
  it('ton: tek kişi > uyarı > kısmi > bilgi > temiz — okunamayan varken asla temiz', () => {
    expect(impactTone({ critical: 1, warning: 3 }, [])).toBe('danger')
    expect(impactTone({ warning: 1 }, ['teams'])).toBe('warning')
    expect(impactTone({}, ['groups'])).toBe('partial')
    expect(impactTone({ info: 2 }, [])).toBe('info')
    expect(impactTone({ hidden: 1 }, [])).toBe('info')
    expect(impactTone({}, [])).toBe('clear')
    expect(impactTone(null, null)).toBe('clear')
  })

  it('sıra: önem → kategori → takım adı', () => {
    const s = sortImpactItems([
      { severity: 'info', category: 'TEAM_LEADER', team_name: 'A' },
      { severity: 'critical', category: 'NOTIFICATION_GROUP', team_name: 'Z' },
      { severity: 'critical', category: 'TEAM_LEADER', team_name: 'Ç' },
      { severity: 'critical', category: 'TEAM_LEADER', team_name: 'C' },
      { severity: 'warning', category: 'TEAM_ADDRESS' },
    ])
    expect(s.map((x) => `${x.severity}:${x.category}:${x.team_name ?? ''}`)).toEqual([
      'critical:TEAM_LEADER:C', 'critical:TEAM_LEADER:Ç', 'critical:NOTIFICATION_GROUP:Z', 'warning:TEAM_ADDRESS:',
      'info:TEAM_LEADER:A',
    ])
    expect(sortImpactItems(null)).toEqual([])
  })

  it('kalem metni ve notları — ham kod gösterilmez', () => {
    expect(impactItemText({ category: 'ESCALATION_CONTACT', level: 'HIGH', team_name: 'Ödeme', sole_levels: ['HIGH'] }, t))
      .toEqual({ text: 'uimp.cat.ESCALATION_CONTACT(uimp.level.HIGH)uimp.inTeam(Ödeme)', notes: ['uimp.note.soleLevels(uimp.level.HIGH)'] })
    expect(impactItemText({ category: 'NOTIFICATION_GROUP', group_name: 'NOC', is_default: true, sole: true }, t).notes)
      .toEqual(['uimp.note.defaultGroup', 'uimp.note.soleAddress'])
    expect(impactItemText({ category: 'GRANT_RECEIVED', level: 'EDIT' }, t))
      .toEqual({ text: 'uimp.cat.GRANT_RECEIVED(uimp.unknownTeam|access.level.EDIT)', notes: ['uimp.note.noExpiry'] })
    expect(impactItemText({ category: 'EXEC_SUMMARY', via: 'manager' }, t).text).toBe('uimp.cat.EXEC_SUMMARY.manager')
    expect(impactItemText({ category: 'ONCALL_OVERRIDE', starts_at: '2026-12-05T06:00:00', ends_at: '2026-12-07T06:00:00' }, t).text)
      .toBe('uimp.cat.ONCALL_OVERRIDE(05.12.2026|07.12.2026)')
    expect(impactItemText({ category: 'YENI_KATEGORI', team_name: 'X' }, t).text).toBe('uimp.cat.otheruimp.inTeam(X)')
  })

  it('toplu önizleme kısa etiketleri', () => {
    expect(summaryCodeLabels(['TEAM_LEADER:critical', 'GRANT_RECEIVED', 'BILINMEYEN'], t)).toEqual([
      { code: 'TEAM_LEADER:critical', critical: true, label: 'uimp.short.TEAM_LEADER' },
      { code: 'GRANT_RECEIVED', critical: false, label: 'uimp.short.GRANT_RECEIVED' },
      { code: 'BILINMEYEN', critical: false, label: 'uimp.cat.other' },
    ])
    expect(summaryCodeLabels(undefined, t)).toEqual([])
  })

  it('gün biçimi', () => {
    expect(dayOf('2026-12-03T10:00:00')).toBe('03.12.2026')
    expect(dayOf('')).toBe('')
    expect(dayOf('bozuk-değer')).toBe('bozuk-değer')
  })
})

describe('ayrıcalıklı erişim', () => {
  const PANEL = {
    sections: {
      global_admins: [{ username: 'admin', display_name: 'Kurulum Yöneticisi', system_role: 'ADMIN', auth_source: 'LOCAL', active: true, never_logged_in: true }],
      scoped_admins: [{ username: 'N1', display_name: 'Ayşegül Karaosmanoğlu', system_role: 'ADMIN', auth_source: 'LDAP', active: true,
        last_login_at: '2026-12-01T08:00:00', teams: [{ team_id: 1, team_name: 'Ödeme Sistemleri' }] }],
      widened_roles: [{ role: 'USER', resource: 'sql_playground', action: 'execute', active_users: 40 }],
      write_grants: [
        { owner_team_name: 'Ödeme', grantee_team_name: 'Kart', level: 'EDIT', expires_at: null },
        { owner_team_name: 'Ödeme', grantee_user_name: 'Can', level: 'DELETE', expires_at: '2027-01-01T20:59:59' },
      ],
    },
  }

  it('arama Türkçe duyarlı, takım adında da arar', () => {
    expect(rowMatches('scoped_admins', PANEL.sections.scoped_admins[0], 'ÖDEME')).toBe(true)
    expect(rowMatches('scoped_admins', PANEL.sections.scoped_admins[0], 'ayşegül')).toBe(true)
    expect(rowMatches('widened_roles', PANEL.sections.widened_roles[0], 'sql')).toBe(true)
    expect(rowMatches('write_grants', PANEL.sections.write_grants[0], 'kart')).toBe(true)
    expect(rowMatches('global_admins', PANEL.sections.global_admins[0], 'yok-boyle')).toBe(false)
  })

  it('görünür bölümler: süzgeç + aramada boş bölüm gizli', () => {
    expect(visibleSections(PANEL).map((x) => x.key)).toEqual([...PRIV_SECTIONS])
    expect(visibleSections(PANEL, { section: 'audit' }).map((x) => x.key)).toEqual(['audit'])
    expect(visibleSections(PANEL, { q: 'kart' }).map((x) => x.key)).toEqual(['write_grants'])
  })

  it('süresiz paylaşım sayısı ve Excel satırları (ham kod yok)', () => {
    expect(permanentGrantCount(PANEL)).toBe(1)
    expect(permanentGrantCount({})).toBe(0)
    const rows = privilegedSheetRows(PANEL, t)
    expect(rows[0][0]).toBe('priv.col.section')
    expect(rows).toHaveLength(1 + 1 + 1 + 1 + 2)
    expect(rows[1]).toEqual(['priv.sec.global_admins', 'admin', 'Kurulum Yöneticisi', 'ADMIN', 'priv.local', 'priv.yes', 'priv.neverLoggedIn', ''])
    expect(rows[2][4]).toBe('AD')
    expect(rows[2][6]).toBe('01.12.2026')
    expect(rows[4][7]).toBe('Ödeme · access.level.EDIT · priv.noExpiry')
    expect(shortDay(null)).toBe('')
  })
})

describe('AD eşitlemesi', () => {
  it('tur tonu asla yeşil değil; özet anahtarı', () => {
    expect(adSyncRunTone(null)).toBe('neutral')
    expect(adSyncRunTone({ status: 'DONE', deactivated: 2 })).toBe('info')
    expect(adSyncRunTone({ status: 'DONE', deactivated: 0 })).toBe('neutral')
    expect(adSyncRunTone({ status: 'ABORTED' })).toBe('warning')
    expect(adSyncRunTone({ status: 'INTERRUPTED' })).toBe('danger')
    expect(runSummaryKey({ status: 'ABORTED', outcome: 'THRESHOLD' })).toBe('adsync.sum.threshold')
    expect(runSummaryKey({ status: 'ABORTED', outcome: 'DIRECTORY_UNREADABLE' })).toBe('adsync.sum.other')
    expect(runSummaryKey({ status: 'DRY_RUN' })).toBe('adsync.sum.dry')
    expect(runSummaryKey({ status: 'DONE', deactivated: 0 })).toBe('adsync.sum.clean')
    expect(runSummaryKey(undefined)).toBe('adsync.sum.none')
    // Özet sayısı tek argüman ({0}): deneme / eşik turunda aday sayısı, gerçek turda pasife alınan
    expect(runSummaryCount({ status: 'DRY_RUN', people_total: 4, deactivated: 0 })).toBe(4)
    expect(runSummaryCount({ status: 'ABORTED', outcome: 'THRESHOLD', people_total: 42 })).toBe(42)
    expect(runSummaryCount({ status: 'DONE', deactivated: 3, people_total: 3 })).toBe(3)
    expect(runSummaryCount({ status: 'ABORTED', outcome: 'DIRECTORY_UNREADABLE' })).toBe(0)
    expect(runSummaryCount(null)).toBe(0)
  })

  it('alan etiketi ve zaman biçimi', () => {
    expect(driftFieldLabel('email', t)).toBe('adsync.field.email')
    expect(driftFieldLabel('salary', t)).toBe('adsync.field.other')
    expect(formatRunTime(null)).toBe('—')
    expect(formatRunTime('bozuk')).toBe('—')
    expect(formatRunTime('2026-12-03T10:05:00')).toMatch(/^\d\d\.\d\d\.2026 \d\d:\d\d$/)
    expect(stampTime('')).toBe('')
    expect(stampTime('2026-12-03T10:05:00')).toMatch(/^\d\d\.\d\d\.2026 \d\d:\d\d$/)
  })
})

describe('erişim paylaşımı — süresiz yazma yetkisi', () => {
  const NOW = Date.parse('2026-12-03T10:00:00Z')
  const G = [
    { id: 1, granteeType: 'TEAM', level: 'EDIT', expiresAt: null },
    { id: 2, granteeType: 'USER', level: 'DELETE', expiresAt: null, granteeActive: false },
    { id: 3, granteeType: 'TEAM', level: 'VIEW', expiresAt: null },
    { id: 4, granteeType: 'TEAM', level: 'EDIT', expiresAt: '2027-01-01T20:59:59' },
  ]
  it('yalnız Düzenle / Sil düzeyinde ve bitişsiz', () => {
    expect(G.map((g) => isPermanentWrite(g, NOW))).toEqual([true, true, false, false])
    expect(isPermanentWrite(null, NOW)).toBe(false)
    expect(summarize(G, NOW).permanentWrite).toBe(2)
    expect(filterGrants(G, { state: 'permanent_write' }, NOW).map((g) => g.id)).toEqual([1, 2])
  })
})
