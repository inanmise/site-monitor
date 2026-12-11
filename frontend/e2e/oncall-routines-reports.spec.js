// Nöbet Rutinleri PAKET D (2026-12-11) — yönetici panosu, görev etkinliği, aylık uyum raporu ve denetim izi / PDF doğrula —
// gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280. Rutin uçları `support/oncallRoutineMocks.js`; paket D uçları
// burada (sonra kaydedilen route önce eşleşir).
//  1) Yönetici panosu: tam ekran pencere ekrana sığar, en kötü takım önce, gerçek uzunlukta takım / kişi adı kırpılmaz,
//     bilinmeyen uyum "—" ve gri, hedefler ≥ 40 px; geniş ekranda tablo, dar ekranda kart.
//  2) İstatistik: görev etkinliği önerileri yalnız bilinen nedenlerle.
//  3) Ayarlar: aylık rapor anahtarı açılınca istek yalnız değişen alanı taşır; denetim izi PDF'i indirilir (rapor numarası
//     görünür), "PDF doğrula" veri özetiyle "Özet kayıtlı" der (nötr — dosyayı kanıtlamaz), okunamayan PDF'in nedenini
//     söyler; e-imza değildir notu görünür. Panoda olup bu sayfada listelenmeyen takım açılmaz (bildirim, pano açık kalır).
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport, settle } from './support/layoutAudit.js'
import { mockOncallRoutines, OR_TEAM_ID, OR_TEAM_NAME, OR_OTHER_TEAM_ID, OR_OTHER_TEAM_NAME, OR_NOW, OR_AYSE } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const UID = 'ORA-20261126-7F3A9C21'
const DIGEST = 'c'.repeat(64)
const HIDDEN_TEAM_ID = 9999

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

const ok = (route, data) => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data }) })

function managerData() {
  return {
    window_days: 30,
    weeks: ['2026-W45', '2026-W46', '2026-W47', '2026-W48'],
    summary: { teams: 2, on_time_pct: 81.3, on_time_pct_prev: 85, today: { OVERDUE: 1 }, problems_open: 4, problems_high: 1 },
    teams: [
      {
        team_id: OR_TEAM_ID, team_name: OR_TEAM_NAME, responsible_name: OR_AYSE.name,
        today: { state: 'COMPLETED', required: 6, resolved: 6 },
        compliance: { on_time_pct: 96.7, settled: 21 }, on_time_pct_prev: 92.1,
        problems_open: { total: 1, LOW: 1 },
        trend: [{ week: '2026-W47', on_time_pct: 100, settled: 5 }, { week: '2026-W48', on_time_pct: 80, settled: 5 }],
      },
      {
        team_id: OR_OTHER_TEAM_ID, team_name: OR_OTHER_TEAM_NAME, responsible_name: null,
        today: { state: 'OVERDUE', required: 6, resolved: 2, overdue: 4 },
        compliance: { on_time_pct: null, settled: 0 },
        problems_open: { total: 3, HIGH: 1 }, trend: [],
      },
      {
        // Panoda var ama bu sayfanın genel bakışında yok (modül kapalı): açılmaz, pano açık kalır (inceleme #9)
        team_id: HIDDEN_TEAM_ID, team_name: 'Ödeme Sistemleri ve Kart Operasyonları Altyapı Takımı (Gece Nöbeti)', responsible_name: null,
        today: { state: 'COMPLETED', required: 3, resolved: 3 },
        compliance: { on_time_pct: 99, settled: 20 }, on_time_pct_prev: 99,
        problems_open: { total: 0 }, trend: [],
      },
    ],
  }
}

async function mockPackageD(page, st) {
  st.reportBodies = []
  await page.route((u) => new URL(u).pathname === '/api/oncall-routines/manager', (route) => ok(route, managerData()))
  await page.route((u) => /\/api\/oncall-routines\/teams\/\d+\/task-effectiveness$/.test(new URL(u).pathname), (route) => ok(route, {
    days: 90, tasks_seen: 6,
    review: [{
      task_id: 'd1', title: 'Kurumsal internet bankacılığı giriş akışının uçtan uca doğrulanması (sentetik test sonuçları)',
      section_title: 'Sabah kontrolleri', occurrences: 61, done: 61, skipped: 0, problems: 0, reasons: ['NO_PROBLEMS_FOUND'],
    }],
    top_catchers: [{ task_id: 'd2', title: 'Ödeme sistemleri kuyruk derinliği kontrolü', problems: 7, in_template: true }],
  }))
  await page.route((u) => /\/api\/oncall-routines\/teams\/\d+\/report-settings$/.test(new URL(u).pathname), async (route) => {
    const req = route.request()
    if (req.method() === 'PUT') {
      const body = JSON.parse(req.postData() || '{}')
      st.reportBodies.push(body)
      return ok(route, { changed: true, monthly_report: !!body.monthly_report, can_edit: true, recipient_source: 'MANAGER', recipient_count: 1 })
    }
    return ok(route, {
      monthly_report: false, can_edit: true, recipient_source: 'MANAGER', recipient_count: 1,
      last: { month: '2026-10', status: 'SENT', finished_at: '2026-11-01T06:00:12Z', on_time_pct: 93.2 },
    })
  })
  await page.route((u) => /\/api\/oncall-routines\/teams\/\d+\/audit-reports$/.test(new URL(u).pathname), (route) => ok(route, {
    items: [{ uid: UID, from: '2026-10-27', to: '2026-11-26', rows: 412, created_by_name: OR_AYSE.name, created_at: '2026-11-26T07:10:00Z' }],
  }))
  await page.route((u) => /\/api\/oncall-routines\/teams\/\d+\/audit-trail\.pdf$/.test(new URL(u).pathname), (route) => route.fulfill({
    status: 200, contentType: 'application/pdf', body: Buffer.from('%PDF-1.7\n%%EOF\n'),
    headers: { 'Content-Disposition': `attachment; filename="nobet-rutini-denetim-izi-${UID}.pdf"`, 'X-Report-Uid': UID, 'X-Report-Data-Sha256': DIGEST },
  }))
  await page.route((u) => new URL(u).pathname === '/api/oncall-routines/audit-reports/verify', (route) => (
    String(route.request().headers()['content-type'] || '').startsWith('multipart/')
      ? ok(route, { result: 'NOT_FOUND', pdf_read: 'unreadable' })
      : ok(route, {
    result: 'DATA_MATCH',
    report: { uid: UID, team_name: OR_TEAM_NAME, from: '2026-10-27', to: '2026-11-26', created_by_name: OR_AYSE.name, created_at: '2026-11-26T07:10:00Z', data_sha256: DIGEST },
  })))
}

async function openRoutines(page, search = '') {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      sessionStorage.setItem('sm.gaps.prompted', 'demo')
    } catch { /* yoksay */ }
  })
  await mockApi(page)
  const st = await mockOncallRoutines(page)
  await mockPackageD(page, st)
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri paket D — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('yönetici panosu', async ({ page }) => {
      test.setTimeout(120_000)
      await openRoutines(page)
      await page.locator('[data-slot="or-mgr-open"]').click()
      const panel = page.locator('[data-slot="or-mgr"]')
      await expect(panel).toHaveAttribute('data-state', 'ok')
      await settle(page)
      const list = page.locator('[data-slot="or-mgr-list"]')
      const layout = await list.getAttribute('data-layout')
      const rowSel = layout === 'table' ? '[data-slot="or-mgr-row"]' : '[data-slot="or-mgr-card"]'
      await expect(page.locator(rowSel).first()).toHaveAttribute('data-team', String(OR_OTHER_TEAM_ID))
      await expect(page.locator(`${rowSel}[data-team="${OR_OTHER_TEAM_ID}"] [data-slot="or-mgr-ontime"]`)).toHaveAttribute('data-tone', 'unknown')
      await expect(panel.getByText(OR_OTHER_TEAM_NAME)).toBeVisible()
      await expect(panel.getByText(OR_AYSE.name).first()).toBeVisible()
      await expectInViewport(page.locator('[role="dialog"]').first(), vp, 'manager panel')
      await checkLayout(page, `manager panel ${vp.name}`, '[data-slot="or-mgr"]')
      // Bu sayfada listelenmeyen takım açılmaz: bildirim çıkar, pano açık kalır (inceleme #9)
      await page.locator(`${rowSel}[data-team="${HIDDEN_TEAM_ID}"] [data-slot="or-mgr-team"]`).click()
      await expect(page.getByText(tx('or.mgr.teamNotHere'))).toBeVisible()
      await expect(panel).toBeVisible()
      await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toHaveCount(1)
      // Takım adı o takımın rutinini açar, pano kapanır
      await page.locator(`${rowSel}[data-team="${OR_TEAM_ID}"] [data-slot="or-mgr-team"]`).click()
      await expect(panel).toHaveCount(0)
    })

    test('istatistik — görev etkinliği', async ({ page }) => {
      test.setTimeout(120_000)
      await openRoutines(page, '&or_view=stats')
      const eff = page.locator('[data-slot="or-eff"]')
      await expect(eff.locator('[data-slot="or-eff-review-item"]')).toHaveCount(1)
      await expect(eff.locator('[data-reason="NO_PROBLEMS_FOUND"]')).toHaveText(tx('or.eff.reason.NO_PROBLEMS_FOUND'))
      await expect(eff.locator('[data-slot="or-eff-catcher"]')).toHaveCount(1)
      await eff.scrollIntoViewIfNeeded()
      await checkLayout(page, `effectiveness ${vp.name}`, '[data-slot="or-eff"]')
    })

    test('ayarlar — aylık rapor, denetim izi ve PDF doğrula', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page, '&or_view=settings')
      const monthly = page.locator('[data-slot="or-rep-monthly"]')
      await expect(monthly.locator('[data-slot="or-rep-monthly-last"]')).toHaveAttribute('data-status', 'SENT')
      await monthly.locator('[data-slot="or-rep-monthly-switch"]').click()
      await expect.poll(() => st.reportBodies.length).toBe(1)
      expect(st.reportBodies[0]).toEqual({ monthly_report: true })
      await expect(monthly.locator('[data-slot="or-rep-monthly-switch"]')).toHaveAttribute('data-state', 'checked')

      const audit = page.locator('[data-slot="or-rep-audit"]')
      await expect(audit.locator('[data-slot="or-audit-not-esign"]')).toHaveText(tx('or.audit.notESignature'))
      await expect(audit.locator('[data-slot="or-audit-item"]')).toHaveCount(1)
      const dl = page.waitForEvent('download')
      await audit.locator('[data-slot="or-audit-build"]').click()
      const file = await dl
      expect(file.suggestedFilename()).toContain(UID)
      await expect(audit.locator('[data-slot="or-audit-last-built"]')).toContainText(UID)
      await audit.scrollIntoViewIfNeeded()
      await checkLayout(page, `report cards ${vp.name}`, '[data-slot="or-report-cards"]')

      await audit.locator('[data-slot="or-audit-verify-open"]').click()
      const dialog = page.locator('[data-slot="or-verify"]')
      await expect(dialog).toBeVisible()
      await page.getByRole('button', { name: tx('or.verify.mode.digest') }).click()
      await page.locator('[data-slot="or-verify-digest"]').fill(DIGEST.toUpperCase())
      await page.locator('[data-slot="or-verify-run"]').click()
      const result = page.locator('[data-slot="or-verify-result"]')
      await expect(result).toHaveAttribute('data-result', 'DATA_MATCH')
      // Özet kayıtlı = dosyanın değişmediğini kanıtlamaz → nötr bilgi, yeşil değil (inceleme #5)
      await expect(result).toHaveAttribute('data-tone', 'info')
      await expect(result).toContainText(tx('or.verify.result.DATA_MATCH'))
      await settle(page)
      await expectInViewport(page.locator('[role="dialog"]').last(), vp, 'verify dialog')
      await checkLayout(page, `verify dialog ${vp.name}`, '[data-slot="or-verify"]')
      // Okunamayan PDF sessiz "bulunamadı" değil: nedeni söylenir (inceleme #17)
      await page.getByRole('button', { name: tx('or.verify.mode.file') }).click()
      await page.locator('[data-slot="or-verify-file"]').setInputFiles({ name: 'rapor.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-1.7\n%%EOF\n') })
      await page.locator('[data-slot="or-verify-run"]').click()
      await expect(page.locator('[data-slot="or-verify-pdf-read"]')).toHaveAttribute('data-read', 'unreadable')
      await expect(page.locator('[data-slot="or-verify-pdf-read"]')).toHaveText(tx('or.verify.pdfRead.unreadable'))
      await settle(page)
      await expectInViewport(page.locator('[role="dialog"]').last(), vp, 'verify dialog')
      await checkLayout(page, `verify dialog ${vp.name}`, '[data-slot="or-verify"]')
    })
  })
}
