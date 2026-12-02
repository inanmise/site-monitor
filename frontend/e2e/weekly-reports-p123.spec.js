// Haftalık Raporlar — paket 1 + 2 + 3 (2026-11-26). Gerçek uygulama rotası, API tamamen mock'lu (yalnız /api/).
// Telefon (390, dokunmatik), tablet (768, dokunmatik) ve dizüstünde (1280) İŞLEVSEL sonuç (istek + yanıttan sonraki
// arayüz) ve yerleşim (taşma yok, ad kırpılmaz, dokunma hedefi ≥ 40 px) ölçülür:
//   - P1 onaylayanlar bandı (uzun AD adları sarar) + P3 onaydan geri çekme: 409 WEEKLY_REPORT_STATE_CHANGED yarışında
//     sunucu metni + rapor yeniden okunur; ikinci denemede rapor taslağa döner, düzenlenebilir.
//   - P12 alıcı önizlemesi: okunamazsa "okunamadı" + yeniden dene (asla "alıcı yok"); sonra adlar; İptal → gönderim yok.
//   - P11 Ctrl+S kaydeder (odak alana döner); değişiklik yokken bildirir; kaydedilmemiş değişiklikte sekme kapatma
//     SORULUR (beforeunload) ve kilit bırakılmaz; uygulama içi "listeye dön" de sorar.
//   - P8 / P9 gerçek yapıştırma (ClipboardEvent) ve sürükle-bırak (DragEvent) olayları: açıklama penceresi, kalite
//     seçimi, sıra ("Görsel 1 / 2"), atla, çok parçalı yükleme gövdesi (dosya adı + açıklama), not imleç konumuna eklenir.
//   - P15 sistemden ekle: okunamazsa yeniden dene; seçilen olay kaydı bölüm notuna tablo olarak eklenir, kayıtla gider.
//     P14 SLA ihlali / yayımlanmamış postmortem rozetleri düzenleyicide.
//   - P4 iade sonrası düzeltme süresi bandı (hafta kapalı, süre açık → düzenlenebilir) + oluşturma ekranında sunucunun
//     400 field=week metni HAFTA adımının altında.
//   - M2 (2026-12-02) görsel silme reddi: 409 WEEKLY_IMAGE_IN_USE (sunucu metni + hafta bağlantıları, uzun etiket sarılır),
//     409 WEEKLY_IMAGE_USE_UNKNOWN, 503 + "Tekrar dene"; görsel listede kalır, hiçbiri "silindi" demez; hafta bağlantısı
//     o raporu uygulama içinde açar.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, json, pathIs, checkLayout } from './support/layoutAudit.js'

/** utils/isoWeek.js isoWeekInfo kopyası (tarayıcıyla aynı yerel saat). */
function isoWeekInfo(d = new Date()) {
  const date = new Date(Date.UTC(d.getFullYear(), d.getMonth(), d.getDate()))
  const dayNum = date.getUTCDay() || 7
  date.setUTCDate(date.getUTCDate() + 4 - dayNum)
  const yearStart = new Date(Date.UTC(date.getUTCFullYear(), 0, 1))
  return { year: date.getUTCFullYear(), week: Math.ceil(((date - yearStart) / 86400000 + 1) / 7) }
}
const NOW = isoWeekInfo()
const OLDER = isoWeekInfo(new Date(Date.now() - 21 * 86400000))

const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const PO_NAME = 'Ayşe Yılmaz-Karaosmanoğlu (Dijital Kanallar Direktörlüğü / Ürün Sahibi Kıdemli Uzmanı)'
const TEAM_ADMIN_NAME = 'Mehmet Can Demirbilek (Teknoloji Grup Müdürlüğü / Kanal Yönetimi Takım Lideri)'
const CONTENT = JSON.stringify({
  version: 1,
  item1: { urgent: 1, high: 0, medium: 0, low: 0, total: 1, status_counts: { working: 1, planned: 0, on_hold: 0, done: 0 }, notes_md: '', tracking_url: '' },
  item2: { open_incidents: 0, problem_records: 0, postmortems: 0, notes_md: '' }, item3: { notes_md: '' }, item4: { channels: [] },
})
const report = (id, status, extra = {}) => ({
  id, team_id: 1, report_year: NOW.year, week_no: NOW.week, week_label: `${NOW.year}-W${String(NOW.week).padStart(2, '0')}`,
  status, version: 4, content_json: CONTENT, created_by: 'demo', updated_by: 'demo', updated_at: '2026-11-15T09:00:00', score: 60, ...extra,
})
const DRAFT = report(11, 'DRAFT')
const PENDING = report(12, 'PENDING_APPROVAL', { submitted_at: '2026-11-24T10:00:00' })

const WITHDRAW_LOST = 'The report was approved by the PO a moment ago, so it can no longer be withdrawn. The current report has been reloaded.'
const WEEK_ERROR = 'You can only open this week\'s or last week\'s report; ask a global administrator for an older week.'
const RECIPIENTS = {
  submit: { to: [{ name: PO_NAME, email: 'ayse.yilmaz-karaosmanoglu@example.com' }], cc: [], passive_hidden: 1 },
  approve: { to: [{ name: TEAM_ADMIN_NAME, email: 'mehmet.demirbilek@example.com' }], cc: [], passive_hidden: 0 },
  reject: { to: [{ name: 'SY-A', email: 'sy-a@example.com' }], passive_hidden: 0 },
  problems: [],
}
const INCIDENTS = [
  {
    id: 301, title: 'Mobil bankacılık giriş servisi yanıt vermedi — OTP doğrulama zaman aşımına düştü (bölge: İstanbul veri merkezi)',
    severity: 'CRITICAL', status: 'RESOLVED', occurred_at: '2026-11-24T07:15:00', resolved_at: '2026-11-24T08:40:00',
    duration_minutes: 85, sla_breached: true, postmortem_status: 'DRAFT',
  },
  {
    id: 302, title: 'Kart başvuru formu yavaşladı', severity: 'MEDIUM', status: 'OPEN', occurred_at: '2026-11-25T12:00:00',
    resolved_at: null, duration_minutes: null, sla_breached: false, postmortem_status: null,
  },
]
const PIXEL_PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==', 'base64')

/**
 * Global OLMAYAN kullanıcı (USER, takım 1). Haftalık uçlar mockApi'den SONRA kaydedilir (önce gelir).
 * @param opts.rows         liste / tekil okuma satırları
 * @param opts.detail       (row) => GET /{id} sarmalayıcısına eklenecek sunucu alanları
 * @param opts.withdraw     sıradaki geri çekme yanıtları [{ status, body }]
 * @param opts.recipients   sıradaki alıcı önizlemesi yanıtları [{ status, body }] (bitince başarı + RECIPIENTS)
 * @param opts.facts        sıradaki "sistemden ekle" yanıtları [{ status, body }] (bitince başarı + INCIDENTS)
 * @param opts.suggestions  öneriler verisi
 * @param opts.onCreate     (body) => { status, body }
 * @param opts.deleteImage  sıradaki görsel silme yanıtları [{ status, body }] (bitince başarı)
 */
async function p123Mock(page, opts = {}) {
  await mockApi(page, { role: 'USER', globalAdmin: false })
  await page.route(pathIs('/api/me'), json({
    success: true, username: 'demo', display_name: 'Demo Kullanıcı', system_role: 'USER', global_admin: false,
    weekly_reports_visible: true, team_id: 1, team_name: LONG_TEAM, team_ids: [1], team_names: [LONG_TEAM],
    tour: { status: 'dismissed', version: 99 },
  }))
  const state = {
    rows: (opts.rows || []).map((r) => ({ ...r })), puts: [], submits: [], withdraws: [], uploads: [], facts: [],
    recipients: 0, gets: 0, unlocks: 0, creates: [], deletes: [],
  }
  const deleteQ = [...(opts.deleteImage || [])]
  const withdrawQ = [...(opts.withdraw || [])]
  const recipientsQ = [...(opts.recipients || [])]
  const factsQ = [...(opts.facts || [])]
  let nextImage = 501
  await page.route((u) => new URL(u).pathname.startsWith('/api/weekly-reports'), async (route) => {
    const req = route.request()
    const url = new URL(req.url())
    const p = url.pathname
    const m = req.method()
    const body = () => { try { return JSON.parse(req.postData() || '{}') } catch { return {} } }
    const send = (b, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(b) })
    if (/^\/api\/weekly-reports\/images\/\d+$/.test(p)) {
      if (m === 'GET') return route.fulfill({ status: 200, contentType: 'image/png', body: PIXEL_PNG })
      if (m === 'DELETE') {
        state.deletes.push(Number(p.split('/').pop()))
        const r = deleteQ.shift() || { status: 200, body: { success: true } }
        return send(r.body, r.status)
      }
      return send({ success: true })
    }
    const one = p.match(/^\/api\/weekly-reports\/(\d+)(\/[a-z-]+)?$/)
    const row = one ? state.rows.find((r) => r.id === Number(one[1])) : null
    if (p === '/api/weekly-reports' && m === 'GET') return send({ success: true, data: state.rows, rejected_edit_days: 7 })
    if (p === '/api/weekly-reports' && m === 'POST') {
      const b = body()
      state.creates.push(b)
      const r = opts.onCreate ? opts.onCreate(b) : { status: 200, body: { success: true, data: { id: 99 } } }
      return send(r.body, r.status)
    }
    if (p === '/api/weekly-reports/years') return send({ success: true, data: [NOW.year] })
    if (!one) return send({ success: true, data: null })
    const sub = one[2] || ''
    if (sub === '' && m === 'GET') {
      state.gets++
      if (!row) return send({ success: false, error: 'Rapor bulunamadı' }, 404)
      return send({
        success: true,
        data: { report: row, images: [], manager_contact_missing: false, team_channels: [], lock_holder: null, rejected_edit_days: 7, ...(opts.detail ? opts.detail(row) : {}) },
      })
    }
    if (sub === '' && m === 'PUT') {
      const b = body()
      state.puts.push(b)
      if (row) { row.version = b.version + 1; row.content_json = b.content_json }
      return send({ success: true, data: { version: b.version + 1, status: 'DRAFT' } })
    }
    if (sub === '/lock') return send({ success: true, data: { acquired: true } })
    if (sub === '/unlock') { state.unlocks++; return send({ success: true }) }
    if (sub === '/submit') { state.submits.push(Number(one[1])); return send({ success: true, po_mail: 'SENT' }) }
    if (sub === '/withdraw') {
      state.withdraws.push(Number(one[1]))
      const r = withdrawQ.shift() || { status: 200, body: { success: true } }
      if (r.status === 200 && row) row.status = 'DRAFT'
      return send(r.body, r.status)
    }
    if (sub === '/recipients') {
      state.recipients++
      const r = recipientsQ.shift() || { status: 200, body: { success: true, data: RECIPIENTS } }
      return send(r.body, r.status)
    }
    if (sub === '/facts') {
      state.facts.push(url.searchParams.get('kind'))
      const r = factsQ.shift() || { status: 200, body: { success: true, data: { kind: url.searchParams.get('kind'), rows: INCIDENTS, truncated: false } } }
      return send(r.body, r.status)
    }
    if (sub === '/images' && m === 'POST') {
      const raw = (req.postDataBuffer() || Buffer.alloc(0)).toString('latin1')
      const id = nextImage++
      state.uploads.push({ id, raw })
      return send({ success: true, data: { id, caption: null, content_type: 'image/png', size_bytes: 1000 } })
    }
    if (sub === '/suggestions') return send({ success: true, data: opts.suggestions ?? null })
    if (sub === '/comments' || sub === '/mails') return send({ success: true, data: [] })
    return send({ success: true, data: null })   // kpis, monitoring-stats, previous
  })
  return state
}

const toast = (page, re) => page.locator('[data-sonner-toast]').filter({ hasText: re })
const closeToasts = async (page) => {
  await page.locator('[data-sonner-toast]').evaluateAll((els) => els.forEach((e) => e.querySelector('[data-close-button]')?.click()))
  await expect(page.locator('[data-sonner-toast]')).toHaveCount(0)
}

/** Bölüm notu alanı (tembel Markdown editörü yüklenene dek bekler). */
async function notesOf(page, section) {
  const ta = page.locator(`[data-slot="wr-section"][data-section="${section}"] [data-slot="wr-md-drop"] textarea`).first()
  await expect(ta).toBeVisible({ timeout: 20_000 })
  return ta
}

/** Gerçek ClipboardEvent: tarayıcıda üretilen PNG'yi `caret` konumunda yapıştırır. */
async function pasteImage(ta, caret) {
  await ta.evaluate(async (el, at) => {
    const c = document.createElement('canvas'); c.width = 1400; c.height = 800
    const g = c.getContext('2d')
    for (let i = 0; i < 600; i++) { g.fillStyle = `hsl(${(i * 37) % 360} 70% 50%)`; g.fillRect((i * 53) % 1400, (i * 71) % 800, 40, 24) }
    const blob = await new Promise((r) => c.toBlob(r, 'image/png'))
    const dt = new DataTransfer()
    dt.items.add(new File([blob], 'image.png', { type: 'image/png' }))
    el.focus()
    el.setSelectionRange(at, at)
    el.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }))
  }, caret)
}

/** Gerçek DragEvent (dragover + drop): `files` = [{ name, type }] — görsel türleri tarayıcıda çizilir, diğerleri metin. */
async function dropFiles(target, files) {
  await target.evaluate(async (el, list) => {
    const dt = new DataTransfer()
    for (const f of list) {
      if (f.type.startsWith('image/')) {
        const c = document.createElement('canvas'); c.width = 320; c.height = 200
        const g = c.getContext('2d'); g.fillStyle = f.color || '#2563eb'; g.fillRect(0, 0, 320, 200)
        const blob = await new Promise((r) => c.toBlob(r, f.type))
        dt.items.add(new File([blob], f.name, { type: f.type }))
      } else {
        dt.items.add(new File(['düz metin'], f.name, { type: f.type }))
      }
    }
    const opts = { dataTransfer: dt, bubbles: true, cancelable: true }
    el.dispatchEvent(new DragEvent('dragover', opts))
    el.dispatchEvent(new DragEvent('drop', opts))
  }, files)
}

for (const vp of VIEWPORTS) {
  test.describe(`Haftalık raporlar paket 1–3 — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('onaylayanlar bandı + geri çekme: 409 yarışında sunucu metni ve yeniden okuma, ikinci denemede taslak', async ({ page }) => {
      test.setTimeout(120_000)
      const state = await p123Mock(page, {
        rows: [PENDING],
        detail: () => ({
          can_approve: false, can_withdraw: true, approvers_total: 3,
          approvers: [{ name: PO_NAME, kind: 'po' }, { name: TEAM_ADMIN_NAME, kind: 'team_admin' }],
        }),
        withdraw: [{ status: 409, body: { success: false, code: 'WEEKLY_REPORT_STATE_CHANGED', error: WITHDRAW_LOST, current_status: 'PENDING_APPROVAL' } }],
      })
      await page.goto('/?tab=weeklyreports&w_id=12')
      const bar = page.locator('[data-slot="wr-actions"]')
      const withdrawBtn = bar.locator('[data-slot="wr-withdraw"]')
      await expect(withdrawBtn).toBeVisible({ timeout: 20_000 })
      // P1: onaylayamayan takım üyesine Onayla / İade yok; onaylayanlar adlarıyla, türleriyle
      await expect(bar.getByRole('button', { name: 'Approve', exact: true })).toHaveCount(0)
      const band = page.locator('[data-slot="wr-approvers"]')
      await expect(band).toHaveAttribute('data-state', 'ok')
      await expect(band.locator('[data-slot="wr-approver"]')).toHaveCount(2)
      await expect(band.locator('[data-slot="wr-approver"][data-kind="po"]')).toContainText(PO_NAME)
      await expect(band).toContainText('+1 more')
      await checkLayout(page, `pending approvers@${vp.name}`)

      // 1. deneme: 409 — sunucunun metni, rapor yeniden okunur, başarı denmez
      await withdrawBtn.click()
      const dlg = page.getByRole('dialog').filter({ hasText: 'Withdraw the report from approval?' })
      await expect(dlg).toBeVisible()
      await checkLayout(page, `withdraw dialog@${vp.name}`, '[role="dialog"]')
      const getsBefore = state.gets
      await dlg.getByRole('button', { name: 'Withdraw from approval', exact: true }).click()
      await expect.poll(() => state.withdraws.length).toBe(1)
      await expect(toast(page, WITHDRAW_LOST)).toBeVisible()
      await expect.poll(() => state.gets).toBeGreaterThan(getsBefore)
      await expect(toast(page, /was withdrawn from approval/)).toHaveCount(0)
      await closeToasts(page)

      // 2. deneme: başarı — rapor taslağa döner, düzenlenebilir
      await withdrawBtn.click()
      await page.getByRole('dialog').filter({ hasText: 'Withdraw the report from approval?' })
        .getByRole('button', { name: 'Withdraw from approval', exact: true }).click()
      await expect.poll(() => state.withdraws).toEqual([12, 12])
      await expect(toast(page, /The report was withdrawn from approval; you can edit it again/)).toBeVisible()
      await expect(bar.getByRole('button', { name: 'Submit for Approval', exact: true })).toBeVisible()
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled()
      await expect(bar.locator('[data-slot="wr-withdraw"]')).toHaveCount(0)
      await expect(band).toHaveCount(0)
    })

    test('alıcı önizlemesi: okunamazsa "okunamadı" + yeniden dene, sonra adlar; İptal → gönderim yok', async ({ page }) => {
      test.setTimeout(120_000)
      const state = await p123Mock(page, {
        rows: [DRAFT],
        recipients: [{ status: 503, body: { success: false, error: 'Service Unavailable' } }],
      })
      await page.goto('/?tab=weeklyreports&w_id=11')
      const bar = page.locator('[data-slot="wr-actions"]')
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled({ timeout: 20_000 })
      await bar.getByRole('button', { name: 'Submit for Approval', exact: true }).click()
      const dlg = page.getByRole('dialog').filter({ hasText: 'Submit for approval?' })
      const rcp = dlg.locator('[data-slot="wr-recipients"][data-kind="submit"]')
      await expect(rcp).toHaveAttribute('data-state', 'unreadable')
      await expect(rcp).toContainText("The recipients couldn't be read; this doesn't mean there are none.")
      await expect(rcp.locator('[data-slot="wr-recipients-none"]')).toHaveCount(0)
      await checkLayout(page, `recipients unreadable@${vp.name}`, '[role="dialog"]')
      await rcp.getByRole('button', { name: 'Try again', exact: true }).click()
      await expect(rcp).toHaveAttribute('data-state', 'ok')
      await expect(rcp.locator('[data-slot="wr-recipients-to"]')).toContainText(PO_NAME)
      await expect(rcp.locator('[data-slot="wr-recipients-to"]')).toContainText('ayse.yilmaz-karaosmanoglu@example.com')
      await expect(rcp.locator('[data-slot="wr-recipients-passive"]')).toBeVisible()
      expect(state.recipients).toBe(2)
      await checkLayout(page, `recipients ok@${vp.name}`, '[role="dialog"]')
      await dlg.getByRole('button', { name: 'Cancel', exact: true }).click()
      await expect(dlg).toHaveCount(0)
      await page.waitForTimeout(300)
      expect(state.submits).toHaveLength(0)
    })

    test('Ctrl+S kaydeder; değişiklik yokken bildirir; kaydedilmemiş değişiklikte ayrılma sorulur, kilit bırakılmaz', async ({ page }) => {
      test.setTimeout(120_000)
      const state = await p123Mock(page, { rows: [DRAFT] })
      await page.goto('/?tab=weeklyreports&w_id=11')
      const urgent = page.getByLabel('Urgent', { exact: true })
      const high = page.getByLabel('High', { exact: true })
      await expect(urgent).toBeEnabled({ timeout: 20_000 })
      await urgent.fill('4')
      await page.keyboard.press('Control+s')
      await expect.poll(() => state.puts.length).toBe(1)
      expect(state.puts[0].version).toBe(4)
      expect(JSON.parse(state.puts[0].content_json).item1).toMatchObject({ urgent: 4, total: 4 })
      await expect(toast(page, /Report saved/)).toBeVisible()
      await expect(urgent, 'odak kayıttan sonra alana döner').toBeFocused()
      await closeToasts(page)

      await page.keyboard.press('Control+s')
      await expect(toast(page, 'There are no changes to save.')).toBeVisible()
      expect(state.puts).toHaveLength(1)
      await closeToasts(page)

      // Kaydedilmemiş değişiklik: uygulama içi "listeye dön" sorar; Vazgeç → düzenleyicide kalınır
      await high.fill('2')
      await page.getByRole('button', { name: 'Back to List', exact: true }).first().click()
      const leave = page.getByRole('dialog').filter({ hasText: 'Unsaved Changes' })
      await expect(leave).toBeVisible()
      await checkLayout(page, `leave dialog@${vp.name}`, '[role="dialog"]')
      await leave.getByRole('button', { name: 'Cancel', exact: true }).click()
      await expect(leave).toHaveCount(0)
      await expect(high).toHaveValue('2')

      // Sekme kapatma (beforeunload) SORULUR; vazgeçilince sayfa açık kalır ve kilit BIRAKILMAZ
      const unlocksBefore = state.unlocks
      let seen = null
      page.once('dialog', async (d) => { seen = d.type(); await d.dismiss() })
      await page.close({ runBeforeUnload: true })
      await expect.poll(() => seen).toBe('beforeunload')
      expect(page.isClosed()).toBe(false)
      await expect(high).toHaveValue('2')
      expect(state.unlocks).toBe(unlocksBefore)
    })

    test('görsel yapıştır + sürükle-bırak: gerçek olaylar, kalite, sıra ve atla, yükleme gövdesi, imleç konumu', async ({ page }) => {
      test.setTimeout(150_000)
      const state = await p123Mock(page, { rows: [DRAFT] })
      await page.goto('/?tab=weeklyreports&w_id=11')
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled({ timeout: 20_000 })
      const ta = await notesOf(page, 'item1')
      await ta.fill('Başlangıç\nSon')

      // Yapıştır (panodaki ekran görüntüsü) → açıklama penceresi
      await pasteImage(ta, 'Başlangıç'.length)
      const dlg = page.getByRole('dialog').filter({ hasText: 'Upload Image' })
      const box = dlg.locator('[data-slot="wr-img-upload"]')
      await expect(box).toBeVisible()
      await expect(box).toHaveAttribute('data-quality', 'mail')
      await expect(box.locator('[data-slot="wr-img-size"]')).toBeVisible({ timeout: 15_000 })
      await checkLayout(page, `paste dialog@${vp.name}`, '[role="dialog"]')
      // P9: okunaklı seçilince özgün dosya yeniden küçültülür
      await box.locator('[data-slot="wr-img-quality"] [role="radio"]').nth(1).click()
      await expect(box).toHaveAttribute('data-quality', 'legible')
      await expect(box.locator('[data-slot="wr-img-size"]')).toBeVisible({ timeout: 15_000 })
      await dlg.getByLabel('Image caption (optional)').fill('Haftalık grafik')
      await dlg.getByRole('button', { name: 'Insert', exact: true }).click()
      await expect.poll(() => state.uploads.length).toBe(1)
      expect(state.uploads[0].raw).toMatch(/filename="ekran-goruntusu-\d{8}-\d{6}\.(png|jpg)"/)
      expect(state.uploads[0].raw).toContain('name="caption"')
      await expect(dlg).toHaveCount(0)
      const v1 = await ta.inputValue()
      const img1 = v1.indexOf('![Haftalık grafik](/api/weekly-reports/images/501)')
      expect(img1, 'görsel imleç konumuna (iki satırın arasına)').toBeGreaterThan(v1.indexOf('Başlangıç'))
      expect(img1).toBeLessThan(v1.indexOf('Son'))

      // Sürükle-bırak: iki görsel → sıra, ilki atlanır, ikincisi eklenir
      await dropFiles(ta, [{ name: 'birinci.png', type: 'image/png', color: '#dc2626' }, { name: 'ikinci.png', type: 'image/png', color: '#16a34a' }])
      const dlg2 = page.getByRole('dialog').filter({ hasText: 'Upload Image' })
      await expect(dlg2.locator('[data-slot="wr-img-queue"]')).toHaveText('Image 1 of 2')
      await expect(dlg2).toContainText('birinci.png')
      await checkLayout(page, `drop dialog@${vp.name}`, '[role="dialog"]')
      await dlg2.locator('[data-slot="wr-img-skip"]').click()
      await expect(dlg2.locator('[data-slot="wr-img-queue"]')).toHaveText('Image 2 of 2')
      await expect(dlg2).toContainText('ikinci.png')
      await expect(dlg2.locator('[data-slot="wr-img-size"]')).toBeVisible({ timeout: 15_000 })
      await dlg2.getByRole('button', { name: 'Insert', exact: true }).click()
      await expect.poll(() => state.uploads.length).toBe(2)
      expect(state.uploads[1].raw).toMatch(/filename="ikinci\.(png|jpg)"/)
      await expect(dlg2).toHaveCount(0)
      await expect.poll(() => ta.inputValue()).toContain('/api/weekly-reports/images/502')
      expect(await ta.inputValue()).not.toContain('birinci')

      // Görsel olmayan dosya bırakılırsa pencere açılmaz, neden söylenir
      await dropFiles(ta, [{ name: 'not.txt', type: 'text/plain' }])
      await expect(toast(page, /There is no image among the dropped files/)).toBeVisible()
      await expect(page.getByRole('dialog').filter({ hasText: 'Upload Image' })).toHaveCount(0)
      expect(state.uploads).toHaveLength(2)
    })

    // İnceleme H1 (2026-11-26): açıklama GERÇEK tuş vuruşlarıyla yazılır (pressSequentially → keyup, tıklama → mouseup).
    // Eskiden açıklama kutusunun keyup / mouseup olayları React ağacında not alanına kabarıyor, notun imleci açıklamanın
    // konumuna (ör. 3) kayıyor ve görsel notun ortasına giriyordu; kuyruktaki her görsel aynı yanlış konuma düşüyordu.
    test('H1: açıklama klavyeyle yazılırken not imleci kaymaz; iki görsel kayıtlı imlece ve SIRAYLA eklenir', async ({ page }) => {
      test.setTimeout(150_000)
      const state = await p123Mock(page, { rows: [DRAFT] })
      await page.goto('/?tab=weeklyreports&w_id=11')
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled({ timeout: 20_000 })
      const ta = await notesOf(page, 'item1')
      const intro = 'Giriş paragrafı burada duruyor.'
      await ta.fill(`${intro}\nKapanış`)
      // İmleç klavyeyle (gerçek keyup) birinci satırın sonuna
      await ta.focus()
      await ta.press('Control+Home')
      await ta.press('End')
      await dropFiles(ta, [{ name: 'bir.png', type: 'image/png', color: '#dc2626' }, { name: 'iki.png', type: 'image/png', color: '#16a34a' }])
      const dlg = page.getByRole('dialog').filter({ hasText: 'Upload Image' })
      await expect(dlg.locator('[data-slot="wr-img-queue"]')).toHaveText('Image 1 of 2')
      await expect(dlg.locator('[data-slot="wr-img-size"]')).toBeVisible({ timeout: 15_000 })
      const cap = dlg.getByLabel('Image caption (optional)')
      await cap.click()                                         // mouseup açıklama kutusunda
      await cap.pressSequentially('Bir', { delay: 25 })         // her tuş keyup
      await cap.press('ArrowLeft')
      await cap.press('End')
      await dlg.getByRole('button', { name: 'Insert', exact: true }).click()
      await expect.poll(() => state.uploads.length).toBe(1)
      await expect(dlg.locator('[data-slot="wr-img-queue"]')).toHaveText('Image 2 of 2')
      await expect(dlg.locator('[data-slot="wr-img-size"]')).toBeVisible({ timeout: 15_000 })
      await cap.click()
      await cap.pressSequentially('İki', { delay: 25 })
      await dlg.getByRole('button', { name: 'Insert', exact: true }).click()
      await expect.poll(() => state.uploads.length).toBe(2)
      await expect(dlg).toHaveCount(0)
      const v = await ta.inputValue()
      expect(v.startsWith(intro), 'notun başı bozulmadı').toBe(true)
      const a = v.indexOf('**Bir**')
      const i1 = v.indexOf('![Bir](/api/weekly-reports/images/501)')
      const b = v.indexOf('**İki**')
      const i2 = v.indexOf('![İki](/api/weekly-reports/images/502)')
      const end = v.indexOf('Kapanış')
      expect(a, 'birinci görsel imleçte (girişin sonunda)').toBeGreaterThanOrEqual(intro.length)
      expect(i1).toBeGreaterThan(a)
      expect(b, 'ikinci görsel birincinin ARKASINDA').toBeGreaterThan(i1)
      expect(i2).toBeGreaterThan(b)
      expect(end, 'sonraki satır görsellerden sonra').toBeGreaterThan(i2)
      expect(state.uploads[0].raw).toMatch(/filename="bir\.(png|jpg)"/)
      expect(state.uploads[1].raw).toMatch(/filename="iki\.(png|jpg)"/)
    })

    test('sistemden ekle: okunamazsa yeniden dene; seçilen olay kaydı nota tablo olarak eklenir ve kayıtla gider; SLA rozetleri', async ({ page }) => {
      test.setTimeout(120_000)
      const state = await p123Mock(page, {
        rows: [DRAFT],
        suggestions: { alarms_opened: 3, critical_certs: 0, open_incidents: 2, sla_breached_incidents: 1, open_postmortems: 1 },
        facts: [{ status: 503, body: { success: false, error: 'Service Unavailable' } }],
      })
      await page.goto('/?tab=weeklyreports&w_id=11')
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled({ timeout: 20_000 })
      const sec = page.locator('[data-slot="wr-section"][data-section="item2"]')
      // P14: SLA ihlali + yayımlanmamış postmortem rozetleri
      await expect(sec.locator('[data-slot="wr-suggest-sla"]')).toContainText('SLA breached: 1')
      await expect(sec.locator('[data-slot="wr-suggest-postmortems"]')).toContainText('Unpublished: 1')
      const ta = await notesOf(page, 'item2')
      await ta.fill('Bu haftanın olayları:\n\nKapanış notu')
      // İmleç iki satırın arasına (editörün imleç kaydı keyup'ta okunur)
      await ta.evaluate((el) => {
        const at = el.value.indexOf('\n\n') + 1
        el.focus(); el.setSelectionRange(at, at)
        el.dispatchEvent(new KeyboardEvent('keyup', { bubbles: true }))
      })
      await checkLayout(page, `editor suggestions@${vp.name}`)

      await sec.locator('[data-slot="wr-facts-open"]').click()
      const dlg = page.getByRole('dialog').filter({ hasText: 'Add from the system' })
      const facts = dlg.locator('[data-slot="wr-facts"]')
      await expect(facts).toHaveAttribute('data-kind', 'incidents')
      await expect(facts).toHaveAttribute('data-state', 'unreadable')
      await checkLayout(page, `facts unreadable@${vp.name}`, '[role="dialog"]')
      await facts.getByRole('button', { name: 'Try again', exact: true }).click()
      await expect(facts).toHaveAttribute('data-state', 'ok')
      await expect(facts.locator('[data-slot="wr-facts-row"]')).toHaveCount(2)
      await checkLayout(page, `facts ok@${vp.name}`, '[role="dialog"]')
      await facts.locator('[data-slot="wr-facts-row"]').first().getByRole('checkbox').click()
      await expect(facts.locator('[data-slot="wr-facts-row"]').first()).toHaveAttribute('data-selected', 'true')
      await dlg.locator('[data-slot="wr-facts-insert"]').click()
      await expect(dlg).toHaveCount(0)
      await expect(toast(page, 'The selected records were added as a table at the cursor.')).toBeVisible()
      const v = await ta.inputValue()
      expect(v).toContain('|')
      expect(v).toContain('Mobil bankacılık giriş servisi yanıt vermedi')
      expect(v).not.toContain('Kart başvuru formu yavaşladı')
      expect(v.indexOf('Mobil bankacılık')).toBeGreaterThan(v.indexOf('Bu haftanın olayları:'))
      expect(v.indexOf('Mobil bankacılık')).toBeLessThan(v.indexOf('Kapanış notu'))
      expect(state.facts).toEqual(['incidents', 'incidents'])

      await page.keyboard.press('Control+s')
      await expect.poll(() => state.puts.length).toBe(1)
      expect(JSON.parse(state.puts[0].content_json).item2.notes_md).toContain('Mobil bankacılık giriş servisi yanıt vermedi')
    })

    test('M2: görsel silme reddi — başka raporda kullanılıyor (haftalar bağlantı), doğrulanamadı, geçici sorun + tekrar dene; görsel listede kalır', async ({ page }) => {
      test.setTimeout(120_000)
      const LONG_WEEK = `${OLDER.year}-W${String(OLDER.week).padStart(2, '0')} · ${LONG_TEAM}`
      const IN_USE = `This image is also used in another weekly report (${LONG_WEEK}, #14 and others) — deleting it would break it there. To remove it from this report only, delete its link from the text and save.`
      const UNKNOWN = "It couldn't be checked whether the image is used in other reports, so it was not deleted to be safe. To remove it from this report, delete its link from the text and save."
      const inUse = { status: 409, body: { success: false, code: 'WEEKLY_IMAGE_IN_USE', error: IN_USE,
        used_by: [{ report_id: 13, week_label: LONG_WEEK }, { report_id: 14, week_label: '' }], used_more: true } }
      const state = await p123Mock(page, {
        rows: [DRAFT, report(13, 'APPROVED', { report_year: OLDER.year, week_no: OLDER.week, week_label: LONG_WEEK, sent_at: '2026-11-10T10:00:00' })],
        detail: (row) => (row.id === 11 ? { images: [{ id: 77, caption: 'Kanal grafiği (ödeme adımı dönüşüm oranı, son 4 hafta)', size_bytes: 48_000 }] } : {}),
        deleteImage: [
          inUse,
          { status: 409, body: { success: false, code: 'WEEKLY_IMAGE_USE_UNKNOWN', error: UNKNOWN } },
          { status: 503, body: { success: false, code: 'DB_UNAVAILABLE', error: 'The database is temporarily unavailable. Try again in a few seconds.' } },
          inUse,
        ],
      })
      await page.goto('/?tab=weeklyreports&w_id=11')
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled({ timeout: 20_000 })
      const panel = page.locator('[data-slot="wr-images"]')
      await panel.locator('[data-slot="wr-images-toggle"]').click()
      const row = panel.locator('[data-slot="wr-image"]')
      await expect(row).toHaveCount(1)
      const confirmDelete = async () => {
        await row.locator('[data-slot="wr-image-delete"]').click()
        const dlg = page.getByRole('dialog').filter({ hasText: 'Delete the image?' })
        await dlg.getByRole('button', { name: 'Delete image', exact: true }).click()
        await expect(dlg).toHaveCount(0)
      }
      const refusal = row.locator('[data-slot="wr-image-refusal"]')

      // 1) başka raporda kullanılıyor: sunucu metni + hafta bağlantıları (uzun etiket sarılır), görsel listede KALIR
      await confirmDelete()
      await expect(refusal).toHaveAttribute('data-kind', 'in_use')
      await expect(refusal).toContainText('Image is used in another report — not deleted')
      await expect(refusal).toContainText(IN_USE)
      const links = refusal.locator('[data-slot="wr-image-used-by-link"]')
      await expect(links).toHaveCount(2)
      await expect(links.first()).toHaveText(LONG_WEEK)
      await expect(links.first()).toHaveAttribute('href', '?tab=weeklyreports&w_id=13')
      await expect(links.nth(1)).toHaveText('#14')
      await expect(refusal.locator('[data-slot="wr-image-used-more"]')).toHaveText('and other reports')
      await expect(row.locator('[data-slot="wr-image-used-elsewhere"]')).toHaveText('Used in another report')
      await expect(row).toHaveCount(1)
      await expect(toast(page, 'The image was deleted.')).toHaveCount(0)
      await checkLayout(page, `image in use@${vp.name}`)

      // 2) kullanım doğrulanamadı: silinmedi, tekrar dene YOK
      await confirmDelete()
      await expect(refusal).toHaveAttribute('data-kind', 'unknown')
      await expect(refusal).toContainText('Usage could not be verified — not deleted')
      await expect(refusal).toContainText(UNKNOWN)
      await expect(refusal.locator('[data-slot="wr-image-retry"]')).toHaveCount(0)
      await expect(row).toHaveCount(1)
      await checkLayout(page, `image use unknown@${vp.name}`)

      // 3) geçici sorun (503): silinmedi + "Tekrar dene" (onay yeniden sorulmaz) → yeniden "başka raporda"
      await confirmDelete()
      await expect(refusal).toHaveAttribute('data-kind', 'unavailable')
      await expect(refusal).toContainText('Temporary problem — image not deleted')
      const retry = refusal.locator('[data-slot="wr-image-retry"]')
      await expect(retry).toBeVisible()
      await checkLayout(page, `image delete unavailable@${vp.name}`)
      await retry.click()
      await expect.poll(() => state.deletes).toEqual([77, 77, 77, 77])
      await expect(page.getByRole('dialog').filter({ hasText: 'Delete the image?' })).toHaveCount(0)
      await expect(refusal).toHaveAttribute('data-kind', 'in_use')
      await expect(row).toHaveCount(1)
      await expect(toast(page, 'The image was deleted.')).toHaveCount(0)

      // 4) hafta bağlantısı o raporu uygulama içinde açar (kilit bırakılır, sayfa yeniden yüklenmez)
      await page.evaluate(() => { window.__wrSamePage = true })
      const unlocks = state.unlocks
      await links.first().click()
      await expect(page).toHaveURL(/w_id=13/)
      await expect.poll(() => state.unlocks).toBeGreaterThan(unlocks)
      expect(await page.evaluate(() => window.__wrSamePage)).toBe(true)
      await expect(page.locator('[data-slot="wr-image-refusal"]')).toHaveCount(0)
    })

    test('iade sonrası düzeltme süresi bandı + oluşturma ekranında sunucunun hafta hatası', async ({ page }) => {
      test.setTimeout(120_000)
      const until = new Date(Date.now() + 3 * 86400000).toISOString()
      const state = await p123Mock(page, {
        rows: [report(13, 'REJECTED', { report_year: OLDER.year, week_no: OLDER.week, reject_note: 'Bölüm 2 eksik', rejected_at: '2026-11-24T09:00:00' })],
        detail: () => ({ edit_until: until }),
        onCreate: () => ({ status: 400, body: { success: false, code: 'VALIDATION_FAILED', field: 'week', fields: { week: WEEK_ERROR }, error: WEEK_ERROR } }),
      })
      await page.goto('/?tab=weeklyreports&w_id=13')
      const banner = page.locator('[data-slot="wr-rejected-window"]')
      await expect(banner).toBeVisible({ timeout: 20_000 })
      await expect(banner).toContainText('you can fix it and send it for approval again until')
      await expect(page.getByLabel('Urgent', { exact: true })).toBeEnabled()
      await expect(page.getByText("This report is locked for editing", { exact: false })).toHaveCount(0)
      await checkLayout(page, `rejected window@${vp.name}`)

      await page.getByRole('button', { name: 'Back to List', exact: true }).first().click()
      await page.locator('[data-tour="wr-new"]').click({ timeout: 20_000 })
      const screen = page.locator('[data-slot="wr-create"]')
      const cta = screen.locator('[data-slot="wr-create-submit"]')
      await expect(cta).toBeEnabled({ timeout: 10_000 })
      await cta.click()
      await expect.poll(() => state.creates.length).toBe(1)
      const err = screen.locator('[data-field="week"] [data-slot="wr-create-week-error"]')
      await expect(err).toHaveText(WEEK_ERROR)
      await expect(screen.locator('[data-field="week"]')).toHaveAttribute('data-invalid', 'true')
      await expect(screen).toBeVisible()
      await checkLayout(page, `create week error@${vp.name}`)
    })
  })
}
