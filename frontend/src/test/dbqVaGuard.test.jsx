import { describe, it, expect, vi, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import { REPO_ROOT } from './helpers/javaTable.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

// V-A (2026-12-24) — güvenli bağlantılar: parola reddi devresi, hesap parolası süresi, okuma kopyası / yük devretme alanları,
// bağlantı başına günlük çalıştırma sınırı. Saf model kuralları, sunucu sabitleriyle sözleşme, sağlık kartı ve form.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => (s ? `T:${s}` : ''),
  formatDateSec: (s) => (s ? `T:${s}` : ''),
  api: withApiFallback({ monitoring: {
    dbConnections: vi.fn(), createDbConnection: vi.fn(), updateDbConnection: vi.fn(), deleteDbConnection: vi.fn(),
    testDbConnection: vi.fn(), testDbConnectionDraft: vi.fn(),
  } }),
}))
import { api } from '../api/client'
import {
  MAX_EXTRA_HOSTS, MAX_RUNS_PER_DAY, PG_TARGET_SERVER_TYPES, PASSWORD_DANGER_DAYS, PASSWORD_WARN_DAYS, breakerView, changedConnectionPayload,
  emptyForm, extraHostsProblem, formFromProfile, normalizeExtraHosts, passwordExpiryView, payloadFromForm, runsTodayView, validateConnection,
} from '../components/dbquery/connectionModel.js'
import { FAILURE_CODES, NO_RETRY_HINT_CODES, dailyLimitSkipped, dbqueryStatusKey as statusOf, dbqueryStatusLabelKey as statusLabelKey } from '../components/dbquery/dbqueryPageModel.js'
import { ConnectionGuardBadges, BreakerFact, PasswordExpiryFact, RunsTodayFact } from '../components/dbquery/ConnectionGuardParts.jsx'
import ConnectionsManager from '../components/dbquery/ConnectionsManager.jsx'
import DbQueryTestPanel from '../components/dbquery/DbQueryTestPanel.jsx'
import DbQueryMonitorCard from '../components/dbquery/DbQueryMonitorCard.jsx'

const DIR = path.join(REPO_ROOT, 'backend/src/main/java/com/sitemonitor/service/dbquery')
const javaSrc = (f) => { const p = path.join(DIR, f); return fs.existsSync(p) ? fs.readFileSync(p, 'utf8') : '' }

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
})

describe('sunucu sabitleriyle sözleşme', () => {
  const ha = javaSrc('DbConnectionHa.java')
  const guard = javaSrc('DbConnectionGuard.java')
  it.skipIf(!ha)('ek sunucu sınırı ve hedef türleri = DbConnectionHa', () => {
    expect(Number(/MAX_EXTRA_HOSTS\s*=\s*(\d+)/.exec(ha)[1])).toBe(MAX_EXTRA_HOSTS)
    const types = /TARGET_SERVER_TYPES\s*=\s*List\.of\(([^)]*)\)/.exec(ha)[1].match(/"([^"]+)"/g).map((x) => x.slice(1, -1))
    expect(types).toEqual([...PG_TARGET_SERVER_TYPES])
  })
  it.skipIf(!guard)('günlük sınır tavanı ve neden kodları = DbConnectionGuard; her kodun TR + EN metni var', () => {
    expect(Number(/MAX_RUNS_PER_DAY\s*=\s*([\d_]+)/.exec(guard)[1].replace(/_/g, ''))).toBe(MAX_RUNS_PER_DAY)
    for (const name of ['DB_AUTH_BREAKER_OPEN', 'DB_DAILY_LIMIT']) {
      expect(guard).toContain(`${name} = "${name}"`)
      expect(FAILURE_CODES).toContain(name)
      for (const dict of [TR, EN]) {
        expect(dict[`dbq.fail.${name}`], name).toBeTruthy()
        expect(dict[`dbq.fail.${name}.fix`], name).toBeTruthy()
      }
    }
    expect(NO_RETRY_HINT_CODES).toEqual(['DBQUERY_DAILY_LIMIT', 'DBQUERY_AUTH_BREAKER_OPEN'])
  })
  it('dinamik anahtarlar her iki dilde', () => {
    for (const dict of [TR, EN]) {
      for (const tp of ['POSTGRESQL', 'MSSQL', 'ORACLE']) expect(dict[`dbq.conn.ha.intro.${tp}`], tp).toBeTruthy()
      for (const tp of ['POSTGRESQL', 'ORACLE']) expect(dict[`dbq.conn.ph.extraHosts.${tp}`], tp).toBeTruthy()
      for (const v of ['default', ...PG_TARGET_SERVER_TYPES]) {
        expect(dict[`dbq.conn.targetTypeName.${v}`], v).toBeTruthy()
        expect(dict[`dbq.conn.targetTypeHint.${v}`], v).toBeTruthy()
      }
    }
  })
})

describe('ek sunucular ve form kuralları', () => {
  it('normalizeExtraHosts: virgül / noktalı virgül / satır; boş = null', () => {
    expect(normalizeExtraHosts(' a , b;c\nd ')).toBe('a,b,c,d')
    expect(normalizeExtraHosts('  ')).toBeNull()
    expect(normalizeExtraHosts(null)).toBeNull()
  })

  it.each([
    ['', null], ['h2', null], ['h2:5433', null], ['[::1]:5432', null], ['[fe80::1]', null], ['a, b, c, d', null],
    ['a, b, c, d, e', 'extra_hosts_many'], ['h2:0', 'extra_hosts_invalid'], ['h2:99999', 'extra_hosts_invalid'],
    ['h2:ab', 'extra_hosts_invalid'], ['::1', 'extra_hosts_invalid'], ['ho st', 'extra_hosts_invalid'], ['u@h', 'extra_hosts_invalid'],
    ['[::1]x', 'extra_hosts_invalid'],
  ])('extraHostsProblem(%j) → %j', (raw, want) => {
    expect(extraHostsProblem(raw)).toBe(want)
  })

  const valid = (over) => ({ ...emptyForm(3, over.db_type || 'POSTGRESQL'), name: 'B', host: 'h1', database_name: 'db', username: 'u', ...over })

  it('Oracle: ek sunucu TCPS ve SID kipinde reddedilir; SQL Server ek sunucuyu denetlemez', () => {
    expect(validateConnection(valid({ db_type: 'ORACLE', extra_hosts: 'o2' }))).toEqual({})
    expect(validateConnection(valid({ db_type: 'ORACLE', extra_hosts: 'o2', oracle_tcps: true }))).toMatchObject({ extra_hosts: 'extra_hosts_tcps' })
    expect(validateConnection(valid({ db_type: 'ORACLE', extra_hosts: 'o2', oracle_mode: 'SID' }))).toMatchObject({ extra_hosts: 'extra_hosts_sid' })
    expect(validateConnection(valid({ db_type: 'MSSQL', extra_hosts: 'bozuk adres' }))).toEqual({})
  })

  it('günlük sınır: boş = sınırsız; 1..100000; aksi alan hatası', () => {
    expect(validateConnection(valid({ max_runs_per_day: '' }))).toEqual({})
    // V-B: MySQL veritabanı adı isteğe bağlı, kendi karakter kuralı; mysql / sys sistem şemaları varsayılan olamaz
    expect(validateConnection(valid({ db_type: 'MYSQL', database_name: '' }))).toEqual({})
    expect(validateConnection(valid({ db_type: 'MYSQL', database_name: 'mysql_app' }))).toEqual({})
    expect(validateConnection(valid({ db_type: 'MYSQL', database_name: 'a.b' }))).toMatchObject({ database_name: 'database_invalid_mysql' })
    for (const sys of ['mysql', 'SYS', ' Mysql ']) {
      expect(validateConnection(valid({ db_type: 'MYSQL', database_name: sys })), sys).toMatchObject({ database_name: 'database_system' })
    }
    expect(validateConnection(valid({ max_runs_per_day: '500' }))).toEqual({})
    for (const bad of ['0', '100001', '1.5', '-3', 'abc']) {
      expect(validateConnection(valid({ max_runs_per_day: bad })), bad).toMatchObject({ max_runs_per_day: 'runs_range' })
    }
  })

  it('gövde: türe ait alanlar; MSSQL okuma amacı varsayılan açık; boş hedef türü null', () => {
    const pg = payloadFromForm(valid({ extra_hosts: 'h2, h3:5433', pg_target_server_type: 'preferSecondary', max_runs_per_day: '200' }))
    expect(pg).toMatchObject({ extra_hosts: 'h2,h3:5433', pg_target_server_type: 'preferSecondary', max_runs_per_day: 200 })
    expect(pg).not.toHaveProperty('mssql_read_only_intent')
    expect(payloadFromForm(valid({ pg_target_server_type: 'bozuk' })).pg_target_server_type).toBeNull()
    const ms = payloadFromForm(valid({ db_type: 'MSSQL', extra_hosts: 'x' }))
    expect(ms).toMatchObject({ mssql_read_only_intent: true, mssql_multi_subnet_failover: false, max_runs_per_day: null })
    expect(ms).not.toHaveProperty('extra_hosts')
    expect(ms).not.toHaveProperty('pg_target_server_type')
    expect(payloadFromForm(valid({ db_type: 'ORACLE', extra_hosts: 'o2:1522' }))).toMatchObject({ extra_hosts: 'o2:1522' })
  })

  it('düzenleme: ek sunucu değişince türün tüm hedef alanları gider (parola kuralını sunucu işletir); günlük sınır tek başına', () => {
    const profile = { id: 5, team_id: 3, name: 'P', db_type: 'POSTGRESQL', host: 'h1', port: 5432, database_name: 'db', username: 'u',
      ssl_mode: 'require', connect_timeout_ms: 10000, extra_hosts: 'h2', pg_target_server_type: 'secondary', max_runs_per_day: 50 }
    const base = formFromProfile(profile)
    expect(base).toMatchObject({ extra_hosts: 'h2', pg_target_server_type: 'secondary', max_runs_per_day: '50' })
    expect(changedConnectionPayload(base, base)).toEqual({})
    expect(changedConnectionPayload({ ...base, max_runs_per_day: '' }, base)).toEqual({ max_runs_per_day: null })
    const out = changedConnectionPayload({ ...base, extra_hosts: 'h2, h3' }, base)
    expect(out).toMatchObject({ extra_hosts: 'h2,h3', host: 'h1', pg_target_server_type: 'secondary', db_type: 'POSTGRESQL' })
    const ms = formFromProfile({ ...profile, db_type: 'MSSQL', mssql_read_only_intent: false, extra_hosts: null })
    expect(ms.mssql_read_only_intent).toBe(false)
    expect(formFromProfile({ ...profile, db_type: 'MSSQL' }).mssql_read_only_intent).toBe(true)
  })
})

describe('sağlık görünümleri (bilinmeyen asla yeşil değil)', () => {
  it('devre', () => {
    expect(breakerView({})).toEqual({ state: 'absent' })
    expect(breakerView({ health: { auth_breaker: { open: false, fail_count: 0 } } })).toEqual({ state: 'closed', count: 0 })
    expect(breakerView({ health: { auth_breaker: { open: false, fail_count: 2 } } })).toEqual({ state: 'counting', count: 2 })
    expect(breakerView({ health: { auth_breaker: { open: true, fail_count: 3, open_at: 'A', probe_at: null } } }))
      .toEqual({ state: 'open', count: 3, openAt: 'A', probeAt: null })
  })

  it('parola süresi: eşikler 14 / 3; süresiz ve bilinmeyen nötr', () => {
    expect(PASSWORD_WARN_DAYS).toBe(14)
    expect(PASSWORD_DANGER_DAYS).toBe(3)
    const v = (pe) => passwordExpiryView({ health: { password_expiry: pe } })
    expect(v({ state: 'NEVER' })).toMatchObject({ state: 'never', tone: 'muted' })
    expect(v({ state: 'UNKNOWN' })).toMatchObject({ state: 'unknown', tone: 'muted' })
    expect(v({ state: 'EXPIRES', days_left: null })).toMatchObject({ state: 'unknown' })
    expect(v({ state: 'EXPIRES', days_left: 30 })).toMatchObject({ state: 'expires', tone: 'muted', days: 30 })
    expect(v({ state: 'EXPIRES', days_left: 14 })).toMatchObject({ tone: 'warning' })
    expect(v({ state: 'EXPIRES', days_left: 3 })).toMatchObject({ tone: 'danger' })
    expect(v({ state: 'EXPIRES', days_left: -2 })).toMatchObject({ state: 'expired', tone: 'danger' })
  })

  it('bugünkü çalıştırma: sınır yoksa bilinmeyen sayı 0 değil', () => {
    const v = (r) => runsTodayView({ health: { runs: r } })
    expect(v({ limit: null, today: null })).toEqual({ state: 'unlimited', today: null })
    // inceleme 2026-12-24: sınır yokken eski sunucunun gönderdiği bayat sayaç gösterilmez
    expect(v({ limit: null, today: 7 })).toEqual({ state: 'unlimited', today: null })
    expect(v({ limit: 10, today: 4, reached: false })).toEqual({ state: 'counting', limit: 10, today: 4 })
    expect(v({ limit: 10, today: 10, reached: false })).toMatchObject({ state: 'reached' })
    expect(v({ limit: 10, today: null, reached: true })).toMatchObject({ state: 'reached', today: null })
  })

  it('izleme: günlük sınırla atlanan çalıştırma bilinmeyen durumdur, asla yeşil değil', () => {
    const m = { active: true, status: 'OK', skip_reason: 'DB_DAILY_LIMIT', skipped_runs: 3 }
    expect(dailyLimitSkipped(m)).toBe(true)
    expect(statusOf(m)).toBe('unknown')
    expect(statusLabelKey(m)).toBe('dbq.status.dailyLimit')
    expect(dailyLimitSkipped({ ...m, skipped_runs: 0 })).toBe(false)
    expect(dailyLimitSkipped({ ...m, skip_reason: 'DB_BUSY' })).toBe(false)
  })

  it('inceleme 2026-12-24: günlük sınıra takılan izleme ihlal / yavaşlık tonunu korur (sınır yalnız ek not)', () => {
    const lim = { active: true, skip_reason: 'DB_DAILY_LIMIT', skipped_runs: 2 }
    const crit = { ...lim, status: 'BREACH', breach_level: 'CRITICAL' }
    expect(statusOf(crit)).toBe('down')
    expect(statusLabelKey(crit)).toBe('dbq.status.breachCritical')
    const warn = { ...lim, status: 'BREACH', breach_level: 'WARNING' }
    expect(statusOf(warn)).toBe('warn')
    expect(statusLabelKey(warn)).toBe('dbq.status.breachWarning')
    const slow = { ...lim, status: 'OK', slow: true }
    expect(statusOf(slow)).toBe('warn')
    expect(statusLabelKey(slow)).toBe('dbq.status.slow')
    expect(statusOf({ ...lim, status: 'FAIL' })).toBe('down')
    // ölçülmemiş / değerlendirilememiş son sonuç: sınır nedeni söylenir, ton yine bilinmeyen
    expect(statusOf({ ...lim, status: null })).toBe('unknown')
    expect(statusLabelKey({ ...lim, status: null })).toBe('dbq.status.dailyLimit')
    expect(statusOf({ ...lim, status: 'UNKNOWN' })).toBe('unknown')
  })

  it('inceleme 2026-12-24: kritik ihlalde günlük sınır notu kartta ek satır, ton kırmızı kalır', () => {
    render(<DbQueryMonitorCard monitor={{ id: 1, name: 'Sipariş kuyruğu', active: true, status: 'BREACH', breach_level: 'CRITICAL',
      metric_value: 50, row_count: 1, duration_ms: 20, last_check: '2026-12-24T07:00:00', profile_id: 3,
      profile: { id: 3, name: 'Sipariş DB', db_type: 'POSTGRESQL' }, interval_seconds: 300,
      skip_reason: 'DB_DAILY_LIMIT', skipped_runs: 2 }} status="down" />)
    expect(document.querySelector('[data-slot="dbq-daily-limit"]')).not.toBeNull()
    expect(document.body.textContent).not.toContain('Günlük sınır doldu')
  })
})

describe('ConnectionGuardParts', () => {
  const prof = (health) => ({ id: 1, health })
  it('rozetler yalnız dikkat isteyen durumda', () => {
    const { container, rerender } = render(<ConnectionGuardBadges profile={prof({ auth_breaker: { open: false, fail_count: 1 },
      password_expiry: { state: 'EXPIRES', days_left: 40 }, runs: { limit: 10, today: 2 } })} />)
    expect(container.querySelector('[data-slot="dbq-conn-guard-badges"]')).toBeNull()
    rerender(<ConnectionGuardBadges profile={prof({ auth_breaker: { open: true, fail_count: 3 },
      password_expiry: { state: 'EXPIRES', days_left: 2 }, runs: { limit: 10, today: 10, reached: true } })} />)
    expect(container.querySelector('[data-slot="dbq-conn-breaker-badge"]').textContent).toContain('Parola 3 kez reddedildi')
    expect(container.querySelector('[data-slot="dbq-conn-pwexp-badge"]').textContent).toContain('Parola 2 gün sonra doluyor')
    expect(container.querySelector('[data-slot="dbq-conn-runs-badge"]').textContent).toContain('Günlük sınır doldu')
    rerender(<ConnectionGuardBadges profile={prof({ password_expiry: { state: 'EXPIRES', days_left: 0 } })} />)
    expect(container.querySelector('[data-slot="dbq-conn-pwexp-badge"]').textContent).toContain('bugün doluyor')
    rerender(<ConnectionGuardBadges profile={prof({ password_expiry: { state: 'EXPIRES', days_left: -1 } })} />)
    expect(container.querySelector('[data-slot="dbq-conn-pwexp-badge"]').textContent).toContain('süresi doldu')
  })

  it('devre satırı: açık → ne yapılmalı + açılış / son deneme; sayıyor; kapalı', () => {
    const { container, rerender } = render(<BreakerFact profile={prof({ auth_breaker: { open: true, fail_count: 4, open_at: 'X', probe_at: 'Y' } })} />)
    const el = container.querySelector('[data-slot="dbq-conn-breaker"]')
    expect(el.getAttribute('data-state')).toBe('open')
    expect(el.textContent).toContain('üst üste 4 kez')
    expect(el.textContent).toContain('Bağlantıyı dene')
    expect(el.textContent).toContain('T:X')
    expect(el.textContent).toContain('T:Y')
    rerender(<BreakerFact profile={prof({ auth_breaker: { open: false, fail_count: 1 } })} />)
    expect(container.querySelector('[data-slot="dbq-conn-breaker"]').getAttribute('data-state')).toBe('counting')
    rerender(<BreakerFact profile={prof({ auth_breaker: { open: false, fail_count: 0 } })} />)
    expect(container.querySelector('[data-slot="dbq-conn-breaker"]').textContent).toContain('parola kabul ediliyor')
    rerender(<BreakerFact profile={prof({})} />)
    expect(container.querySelector('[data-slot="dbq-conn-breaker"]')).toBeNull()
  })

  it('parola satırı: süresiz açıkça söylenir; bilinmeyen nötr; uyarı / tehlike tonu', () => {
    const { container, rerender } = render(<PasswordExpiryFact profile={prof({ password_expiry: { state: 'NEVER', checked_at: 'C' } })} />)
    const el = () => container.querySelector('[data-slot="dbq-conn-pwexp"]')
    expect(el().textContent).toContain('süresiz')
    expect(el().textContent).toContain('T:C')
    rerender(<PasswordExpiryFact profile={prof({ password_expiry: { state: 'UNKNOWN' } })} />)
    expect(el().getAttribute('data-tone')).toBe('muted')
    expect(el().textContent).toContain('Bilinmiyor')
    rerender(<PasswordExpiryFact profile={prof({ password_expiry: { state: 'EXPIRES', days_left: 10, expires_at: 'E' } })} />)
    expect(el().getAttribute('data-tone')).toBe('warning')
    expect(el().textContent).toContain('10 gün sonra doluyor (T:E)')
    rerender(<PasswordExpiryFact profile={prof({ password_expiry: { state: 'EXPIRES', days_left: 1, expires_at: 'E' } })} />)
    expect(el().textContent).toContain('1 gün sonra doluyor')
    rerender(<PasswordExpiryFact profile={prof({ password_expiry: { state: 'EXPIRES', days_left: -5, expires_at: 'E' } })} />)
    expect(el().getAttribute('data-state')).toBe('expired')
    expect(el().textContent).toContain('veritabanı yöneticisinden')
  })

  it('çalıştırma satırı: sınırsız / sayıyor / doldu', () => {
    const { container, rerender } = render(<RunsTodayFact profile={prof({ runs: { limit: null, today: null } })} />)
    const el = () => container.querySelector('[data-slot="dbq-conn-runs"]')
    expect(el().textContent).toBe('Sınırsız')
    rerender(<RunsTodayFact profile={prof({ runs: { limit: null, today: 7 } })} />)
    // inceleme 2026-12-24: sınır yokken sayaç yazılmaz → eski sunucunun bayat sayısı gösterilmez
    expect(el().textContent).toBe('Sınırsız')
    expect(el().textContent).not.toContain('7')
    rerender(<RunsTodayFact profile={prof({ runs: { limit: 100, today: 40 } })} />)
    expect(el().textContent).toBe('40 / 100')
    rerender(<RunsTodayFact profile={prof({ runs: { limit: 100, today: 100, reached: true } })} />)
    expect(el().getAttribute('data-state')).toBe('reached')
    expect(el().textContent).toContain('sınır doldu')
  })
})

describe('ConnectionsManager — V-A alanları', () => {
  const PG = { id: 7, team_id: 3, team_name: 'Takım A', name: 'Rapor kopyası', db_type: 'POSTGRESQL', host: 'pg1', port: 5432,
    database_name: 'muhasebe', username: 'sm_reader', password_set: true, ssl_mode: 'require', connect_timeout_ms: 10000, can_edit: true,
    extra_hosts: 'pg2:5433', pg_target_server_type: 'preferSecondary', max_runs_per_day: 500,
    health: { state: 'failing', last_test_at: '2026-12-24T09:00:00', last_test_ok: false,
      auth_breaker: { open: true, fail_count: 3, open_at: '2026-12-24T08:00:00' },
      password_expiry: { state: 'EXPIRES', days_left: 2, expires_at: '2026-12-26T00:00:00' },
      runs: { day: '2026-12-24', today: 500, limit: 500, reached: true } },
    used_by: [], tables_used: [] }
  const open = () => render(<ConnectionsManager open onOpenChange={() => {}} teamId={3} teams={[{ id: 3, name: 'Takım A' }]} canEdit />)

  it('liste rozetleri + ayrıntı sağlık satırları', async () => {
    api.monitoring.dbConnections.mockResolvedValue({ success: true, data: [PG] })
    open()
    const row = await waitFor(() => { const r = document.querySelector('[data-slot="dbq-conn-row"][data-id="7"]'); if (!r) throw new Error('yok'); return r })
    expect(row.querySelector('[data-slot="dbq-conn-breaker-badge"]')).not.toBeNull()
    expect(row.querySelector('[data-slot="dbq-conn-runs-badge"]')).not.toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Rapor kopyası' }))
    const d = document.querySelector('[data-slot="dbq-conn-detail"]')
    expect(d.querySelector('[data-slot="dbq-conn-breaker"]').getAttribute('data-state')).toBe('open')
    expect(d.querySelector('[data-slot="dbq-conn-pwexp"]').getAttribute('data-tone')).toBe('danger')
    expect(d.querySelector('[data-slot="dbq-conn-runs"]').textContent).toContain('500 / 500')
  })

  it('form: PG ek sunucular + hedef türü; SQL Server anahtarları; Oracle ek sunucu; hatalar alanın altında', async () => {
    api.monitoring.dbConnections.mockResolvedValue({ success: true, data: [] })
    api.monitoring.createDbConnection.mockResolvedValue({ success: true, data: { ...PG, id: 9 } })
    open()
    fireEvent.click(await screen.findByRole('button', { name: 'Yeni bağlantı' }))
    const form = document.querySelector('[data-slot="dbq-conn-form"]')
    const ha = form.querySelector('[data-slot="dbq-conn-ha"]')
    expect(ha.getAttribute('data-type')).toBe('POSTGRESQL')
    fireEvent.change(within(form).getByLabelText(/^Bağlantı adı/), { target: { value: 'Rapor' } })
    fireEvent.change(within(form).getByLabelText(/^Sunucu/), { target: { value: 'pg1' } })
    fireEvent.change(within(form).getByLabelText(/^Veritabanı$|^Veritabanı \*/), { target: { value: 'db' } })
    fireEvent.change(within(form).getByLabelText(/^Kullanıcı adı/), { target: { value: 'u' } })
    fireEvent.change(within(form).getByLabelText('Ek sunucular'), { target: { value: 'a, b, c, d, e' } })
    fireEvent.change(within(form).getByLabelText('Günlük çalıştırma sınırı'), { target: { value: '0' } })
    fireEvent.click(screen.getByRole('button', { name: 'Kaydet' }))
    expect(within(form).getByText('En çok 4 ek sunucu yazabilirsiniz.')).toBeInTheDocument()
    expect(within(form).getByText(/Günlük sınır 1–100000/)).toBeInTheDocument()
    expect(api.monitoring.createDbConnection).not.toHaveBeenCalled()
    fireEvent.change(within(form).getByLabelText('Ek sunucular'), { target: { value: 'pg2:5433' } })
    fireEvent.change(within(form).getByLabelText('Günlük çalıştırma sınırı'), { target: { value: '250' } })
    fireEvent.change(within(form).getByLabelText('Hedef sunucu türü'), { target: { value: 'secondary' } })
    expect(form.textContent).toContain('Yalnız okuma kopyasına bağlanır')
    fireEvent.click(screen.getByRole('button', { name: 'Kaydet' }))
    await waitFor(() => expect(api.monitoring.createDbConnection).toHaveBeenCalled())
    expect(api.monitoring.createDbConnection.mock.calls[0][0]).toMatchObject({ extra_hosts: 'pg2:5433', pg_target_server_type: 'secondary', max_runs_per_day: 250 })
  })

  it('form türe göre: SQL Server anahtarları (okuma amacı varsayılan açık), Oracle TCPS ek sunucuyu reddeder', async () => {
    api.monitoring.dbConnections.mockResolvedValue({ success: true, data: [] })
    open()
    fireEvent.click(await screen.findByRole('button', { name: 'Yeni bağlantı' }))
    const form = document.querySelector('[data-slot="dbq-conn-form"]')
    const ss = within(form).getByRole('button', { name: 'SQL Server' })
    fireEvent.mouseDown(ss); fireEvent.click(ss)
    expect(within(form).getByRole('switch', { name: /Okuma amaçlı bağlan/ })).toBeChecked()
    expect(within(form).getByRole('switch', { name: /Çok alt ağlı yük devretme/ })).not.toBeChecked()
    expect(within(form).queryByLabelText('Ek sunucular')).toBeNull()
    const ora = within(form).getByRole('button', { name: 'Oracle' })
    fireEvent.mouseDown(ora); fireEvent.click(ora)
    expect(within(form).queryByRole('switch', { name: /Okuma amaçlı bağlan/ })).toBeNull()
    fireEvent.change(within(form).getByLabelText('Ek sunucular'), { target: { value: 'ora2' } })
    fireEvent.click(within(form).getByRole('switch', { name: /TCPS/ }))
    fireEvent.click(screen.getByRole('button', { name: 'Kaydet' }))
    expect(within(form).getByText(/TCPS bağlantısında ek sunucu kullanılamaz/)).toBeInTheDocument()
  })
})

describe('V-A — deneme paneli ve kart', () => {
  it('günlük sınır reddi: bilgi tonu (bekleme), kendi başlığı, bekleme süresi yazılmaz', () => {
    render(<DbQueryTestPanel result={{ error: 'Bağlantının bugünkü sınırı doldu.', code: 'DBQUERY_DAILY_LIMIT' }} />)
    const root = document.querySelector('[data-slot="dbq-test"]')
    expect(root.getAttribute('data-status')).toBe('wait')
    expect(root.textContent).toContain('Bağlantının günlük çalıştırma sınırı doldu')
    expect(root.textContent).toContain('Bağlantının bugünkü sınırı doldu.')
  })

  it('parola reddi devresi: hata tonu, devre başlığı; sorgu çalışmadı', () => {
    render(<DbQueryTestPanel result={{ error: 'Parola 3 kez reddedildi.', code: 'DBQUERY_AUTH_BREAKER_OPEN' }} />)
    const root = document.querySelector('[data-slot="dbq-test"]')
    expect(root.getAttribute('data-status')).toBe('error')
    expect(root.textContent).toContain('Parola reddi devresi açık — sorgu çalıştırılmadı')
  })

  const row = (over = {}) => ({
    id: 1, name: 'Sipariş kuyruğu', active: true, status: 'OK', metric_value: 5, row_count: 1, duration_ms: 20, last_check: '2026-12-24T07:00:00',
    profile_id: 3, profile: { id: 3, name: 'Sipariş DB', db_type: 'POSTGRESQL' }, purpose: 'Bekleyen', interval_seconds: 300, ...over,
  })

  it('kart: günlük sınırla atlanan çalıştırmalar görünür not; sebep yoksa not yok', () => {
    const { unmount } = render(<DbQueryMonitorCard monitor={row({ skip_reason: 'DB_DAILY_LIMIT', skipped_runs: 4 })} status="unknown" />)
    const note = document.querySelector('[data-slot="dbq-daily-limit"]')
    expect(note).not.toBeNull()
    expect(note.textContent).toContain('4 çalıştırma atlandı')
    unmount()
    render(<DbQueryMonitorCard monitor={row({ skip_reason: 'DB_BUSY', skipped_runs: 4 })} status="up" />)
    expect(document.querySelector('[data-slot="dbq-daily-limit"]')).toBeNull()
  })
})
