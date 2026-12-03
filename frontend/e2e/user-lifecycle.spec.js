// Kişi yaşam döngüsü (Y2, 2026-12-03) GERÇEK uygulama yolundan — `?tab=admin&g_tab=…`, API mock'lu. Üç boyutta (390
// dokunmatik, 768 dokunmatik, 1280):
//   - privileged: Ayrıcalıklı erişim panosu bölümleri, okunamayan bölüm adıyla, uzun AD adları kesilmez, dışa aktarım menüsü;
//   - users: AD eşitlemesi kartı (son tur, pasife alınanlar, alan farkı) + kullanıcı silme onayında ayrılma etkisi paneli
//     (tek kişi kalemi kırmızı, okunamayan bölüm "etki yok" DEMEZ); onay penceresi ekrana sığar;
//   - notifyGroups: grup satır menüsünden test postası → onay → adres adres sonuç (ham SMTP metni yok); son test rozeti;
//   - sharing: "Süresiz yazma yetkisi" kutucuğu sayısı ve süzgeci.
// Yerleşim: sayfa yatay kaymaz, öğe ekran dışına çıkmaz, metin kırpılmaz, dokunmatikte hedefler ≥ 40 px (layoutAudit).
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, json, pathIs, checkLayout, settle } from './support/layoutAudit.js'

const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const LONG_PERSON = 'Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)'
const LONG_GROUP = 'Gece Vardiyası Nöbetçi Operasyon ve Ödeme Altyapısı Uyarı Alıcıları Grubu'
const TEAMS = [{ id: 7, name: LONG_TEAM, active: true, email: 'dijital-kanallar@example.com' }, { id: 8, name: 'Ödeme Sistemleri', active: true }]

const PRIVILEGED = {
  generated_at: '2026-12-03T08:00:00',
  counts: { global_admins: 1, scoped_admins: 1, audit: 1, write_grants: 2, never_logged_in: 1 },
  unreadable: ['noc_operators'],
  sections: {
    global_admins: [{ user_id: 1, username: 'admin', display_name: 'Kurulum Yöneticisi', system_role: 'ADMIN', auth_source: 'LOCAL',
      active: true, never_logged_in: true, all_teams: true }],
    scoped_admins: [{ user_id: 'u-2', username: 'N60146', display_name: LONG_PERSON, system_role: 'ADMIN', auth_source: 'LDAP', active: true,
      last_login_at: '2026-12-01T08:00:00', teams: [{ team_id: 7, team_name: LONG_TEAM }, { team_id: 8, team_name: 'Ödeme Sistemleri' }] }],
    audit: [{ user_id: 'u-3', username: 'N70211', display_name: 'Mehmet Emin Çelikkanat-Özdemiroğulları (İç Denetim)', system_role: 'AUDIT',
      auth_source: 'LDAP', active: true, last_login_at: '2026-11-20T08:00:00' }],
    write_grants: [
      { owner_team_name: LONG_TEAM, grantee_team_name: 'Kart Operasyonları ve Müşteri Deneyimi Uygulama Destek', level: 'EDIT', expires_at: null, permanent: true },
      { owner_team_name: 'Ödeme Sistemleri', grantee_user_name: LONG_PERSON, level: 'DELETE', expires_at: '2026-12-09T21:00:00', permanent: false },
    ],
  },
}

const USERS = [
  { id: 2, username: 'N60146', display_name: LONG_PERSON, employee_id: '100002', email: 'aysegul.karaosmanoglu@example.com',
    system_role: 'USER', org_role: 'TECH', team_id: 7, team_ids: [7], active: true, auth_source: 'LDAP',
    last_login_at: '2026-12-01T09:00:00', created_at: '2025-01-01T09:00:00' },
  { id: 3, username: 'N70211', display_name: 'Mehmet Demir', employee_id: '100003', email: 'mehmet@example.com',
    system_role: 'USER', org_role: 'MANAGER', team_id: 8, team_ids: [8], active: true, auth_source: 'LDAP',
    last_login_at: '2026-11-20T09:00:00', created_at: '2025-03-01T09:00:00' },
]
const AD_STATUS = {
  available: true, enabled: true, cron: '0 30 2 * * *', next_fire: '2026-12-03T23:30:00', max_pct: 10, max_min: 5,
  ldap_configured: true, running: false, can_run: true, runs_error: false,
  runs: [{ id: 3, status: 'DONE', outcome: 'OK', deactivated: 1, started_at: '2026-12-02T23:30:00' }],
  last: { id: 3, status: 'DONE', outcome: 'OK', deactivated: 1, finished_at: '2026-12-02T23:31:00',
    people: [{ user_id: 'u-9', username: 'N80999', name: LONG_PERSON, reason: 'DISABLED' }], people_total: 1 },
}
const AD_DRIFT = { available: true, run_at: '2026-12-02T23:31:00',
  rows: [{ id: 'u-2', username: 'N60146', display_name: LONG_PERSON, fields: ['email', 'title', 'department'] }] }
const IMPACT = {
  counts: { critical: 1, warning: 1, info: 1, hidden: 0 },
  unreadable: ['oncall'],
  items: [
    { category: 'NOC_CALL_LIST', severity: 'critical', team_name: LONG_TEAM, position: 1, sole: true },
    { category: 'ESCALATION_CONTACT', severity: 'warning', level: 'HIGH', team_name: LONG_TEAM },
    { category: 'GRANT_RECEIVED', severity: 'info', team_name: 'Ödeme Sistemleri', level: 'VIEW' },
  ],
}

const GROUPS = [
  { id: 21, team_id: 7, name: LONG_GROUP, emails: ['nobet-operasyon-ve-odeme-altyapisi@example.com', 'eski.calisan@example.com'],
    inactive_emails: [], is_default: true, active: true, can_write: true },
]
const TEST_RESULT = {
  ok: false, untested: 0, counts: { accepted: 1, queued: 0, rejected: 1, inactive: 0, disabled: 0, invalid: 0 },
  results: [{ address: 'nobet-operasyon-ve-odeme-altyapisi@example.com', result: 'accepted' }, { address: 'eski.calisan@example.com', result: 'rejected' }],
}

const GRANTS = [
  { id: 1, owner_team_id: 7, owner_team_name: LONG_TEAM, grantee_type: 'TEAM', grantee_team_id: 8, grantee_name: 'Ödeme Sistemleri',
    level: 'EDIT', expires_on: null, expires_at: null, expired: false, created_by: 'demo', created_at: '2026-10-01T08:00:00', can_edit: true },
  { id: 2, owner_team_id: 7, owner_team_name: LONG_TEAM, grantee_type: 'USER', grantee_user_id: 'u-2', grantee_name: LONG_PERSON,
    grantee_active: true, level: 'VIEW', expires_on: null, expires_at: null, expired: false, created_by: 'demo', created_at: '2026-10-01T08:00:00', can_edit: true },
  { id: 3, owner_team_id: 7, owner_team_name: LONG_TEAM, grantee_type: 'TEAM', grantee_team_id: 8, grantee_name: 'Ödeme Sistemleri',
    level: 'DELETE', expires_on: '2099-01-01', expires_at: '2099-01-01T21:00:00', expired: false, created_by: 'demo', created_at: '2026-10-01T08:00:00', can_edit: true },
]

async function mock(page) {
  await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [7] })
  const calls = { testMail: 0, impact: [] }
  await page.route(pathIs('/api/admin/teams'), json({ success: true, data: TEAMS }))
  await page.route(pathIs('/api/admin/privileged-access'), json({ success: true, data: PRIVILEGED }))
  await page.route(pathIs('/api/admin/users/search'), json({ success: true, data: USERS, total: USERS.length, page: 0, total_pages: 1, active_admin_count: 1 }))
  await page.route(pathIs('/api/admin/ad-sync'), json({ success: true, data: AD_STATUS }))
  await page.route(pathIs('/api/admin/ad-sync/drift'), json({ success: true, data: AD_DRIFT }))
  await page.route((u) => /^\/api\/admin\/users\/[^/]+\/impact$/.test(new URL(u).pathname), (route) => {
    calls.impact.push(new URL(route.request().url()).pathname)
    return json({ success: true, data: IMPACT })(route)
  })
  await page.route(pathIs('/api/notification-groups'), json({ success: true, data: { groups: GROUPS, writable_team_ids: ['7'], team_emails: { 7: 'dijital-kanallar@example.com' } } }))
  await page.route(pathIs('/api/notification-groups/usage-counts'), json({ success: true, data: { counts: { 21: 3 }, stamped_open_alerts: {} } }))
  await page.route(pathIs('/api/notification-groups/test-stamps'), json({ success: true, data: { groups: {
    21: { last_at: '2026-12-02T09:00:00', last_ok_at: '2026-11-30T09:00:00', last_result: 'PROBLEM' } } } }))
  await page.route(pathIs('/api/notification-groups/21/test-mail'), (route) => {
    calls.testMail++
    return json({ success: true, data: TEST_RESULT })(route)
  })
  await page.route(pathIs('/api/admin/team-access'), json({ success: true, data: { grants: GRANTS, manageable_teams: [{ id: 7, name: LONG_TEAM }], max_per_team: 200 } }))
  await page.route(pathIs('/api/me/shared-with-me'), json({ success: true, data: { grants: [] } }))
  return calls
}

for (const vp of VIEWPORTS) {
  test.describe(`Person lifecycle — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('privileged access panel: sections, unreadable section named, names wrap, export menu; layout', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page)
      await page.goto('/?tab=admin&g_tab=privileged')
      const panel = page.locator('[data-slot="priv-panel"][data-state="ok"]')
      await expect(panel).toBeVisible({ timeout: 30_000 })
      await expect(panel.locator('[data-slot="priv-unreadable"]')).toBeVisible()
      await expect(panel).toContainText(LONG_PERSON)
      await expect(panel).toContainText(LONG_TEAM)
      await expect(panel.locator('[data-slot="priv-never-badge"]').first()).toBeVisible()
      await settle(page)
      await checkLayout(page, `privileged@${vp.name}`, '[data-slot="priv-panel"]')

      await panel.locator('[data-slot="priv-export"]').click()
      await expect(page.locator('[data-slot="priv-export-csv"]')).toBeVisible()
      await expect(page.locator('[data-slot="priv-export-xlsx"]')).toBeVisible()
      await page.keyboard.press('Escape')
    })

    test('users: AD sync card + delete confirm shows the offboarding impact (single-person item red, unreadable named); layout', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = await mock(page)
      await page.goto('/?tab=admin&g_tab=users&g_adsync=1')
      const card = page.locator('[data-slot="adsync-card"][data-state="ok"]')
      await expect(card).toBeVisible({ timeout: 30_000 })
      await expect(card).toContainText(LONG_PERSON)
      await card.locator('[data-slot="adsync-drift-toggle"]').click()
      await expect(card.locator('[data-slot="adsync-drift-row"]').first()).toContainText(LONG_PERSON)
      await settle(page)
      await checkLayout(page, `adsync@${vp.name}`, '[data-slot="adsync-card"]')

      await page.getByRole('button', { name: `${LONG_PERSON} — Actions` }).first().click()
      await page.getByRole('menuitem', { name: /^Delete$/ }).click()
      const dlg = page.getByRole('alertdialog').or(page.getByRole('dialog')).last()
      const impact = dlg.locator('[data-slot="user-impact"][data-state="ok"]')
      await expect(impact).toBeVisible({ timeout: 15_000 })
      await expect(impact).toHaveAttribute('data-tone', 'danger')
      const items = impact.locator('[data-slot="user-impact-item"]')
      await expect(items.first()).toHaveAttribute('data-severity', 'critical')
      await expect(items.first()).toContainText(LONG_TEAM)
      await expect(impact.locator('[data-slot="user-impact-unreadable"]')).toBeVisible()
      expect(calls.impact.length).toBeGreaterThan(0)
      await settle(page)
      await checkLayout(page, `impact confirm@${vp.name}`, '[role="alertdialog"], [role="dialog"]')
      await page.keyboard.press('Escape')
    })

    test('notification group test mail: confirm → per-address result, no raw SMTP text; last-test badge; layout', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = await mock(page)
      await page.goto('/?tab=admin&g_tab=notifyGroups')
      const stamp = page.locator('[data-slot="ng-test-stamp"]').first()
      await expect(stamp).toBeVisible({ timeout: 30_000 })
      await expect(stamp).toHaveAttribute('data-problem', 'true')
      // Rozet sarar, kesilmez; sayfa yatay kaymaz (tablonun kendisi kendi kabında kayar)
      expect(await stamp.evaluate((el) => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(1)

      await page.getByRole('button', { name: `${LONG_GROUP} — Actions` }).first().click()
      await page.getByRole('menuitem', { name: /^Send test mail$/ }).click()
      const confirm = page.getByRole('alertdialog').or(page.getByRole('dialog')).last()
      await expect(confirm).toContainText(LONG_GROUP)
      await confirm.getByRole('button', { name: /^Send$/ }).click()
      const result = page.locator('[data-slot="recipient-test-result"]')
      await expect(result).toBeVisible({ timeout: 15_000 })
      expect(calls.testMail).toBe(1)
      const rows = result.locator('[data-slot="recipient-test-row"]')
      await expect(rows).toHaveCount(2)
      await expect(rows.nth(0)).toHaveAttribute('data-result', 'accepted')
      await expect(rows.nth(1)).toHaveAttribute('data-result', 'rejected')
      await settle(page)
      await checkLayout(page, `test mail result@${vp.name}`, '[role="alertdialog"], [role="dialog"]')
    })

    test('sharing: permanent write KPI counts EDIT/DELETE without an end date and filters to them; layout', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page)
      await page.goto('/?tab=admin&g_tab=sharing')
      const kpi = page.locator('[data-slot="stat-item"][data-key="permanent_write"]')
      await expect(kpi).toBeVisible({ timeout: 30_000 })
      await expect(kpi).toContainText('1')
      await kpi.click()
      await expect(page).toHaveURL(/g_astate=permanent_write/)
      await expect(page.locator('[data-slot="access-row"]')).toHaveCount(1)
      await settle(page)
      await checkLayout(page, `sharing KPI@${vp.name}`, '[data-slot="stat-item"][data-key="permanent_write"]')
    })
  })
}
