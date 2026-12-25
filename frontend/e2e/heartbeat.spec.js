// Nabız İzleme (12. tür, 2026-11-26) — gerçek tarayıcıda yerleşim ve anahtar akışı. Telefon (390, dokunmatik), tablet (768,
// dokunmatik), dizüstü (1280):
//  1) liste — yedi kart (zamanında, GECİKTİ + kritik alarm, duraklatılmış, ilk sinyal bekleniyor, çalışıyor, BAŞARISIZ, anahtar
//     yok); uzun iş adı TAM görünür; pasif tür → "Şimdi kontrol et" YOK; anahtarsız kartta "Anahtar oluştur";
//  2) ayrıntı derin bağlantıyla "Bağlantı" sekmesi — tam sinyal adresi, örnekler YER TUTUCULU (`SM_HEARTBEAT_KEY`), hiçbir
//     yerde anahtar yok; "Zaman çizelgesi" sekmesi;
//  3) anahtar yenile (örtüşme "1 saat sonra") → açılış penceresi anahtarı BİR KEZ gösterir; "kaydettim" + Bitti → anahtar
//     DOM'dan ve depolamadan gider; istek gövdesi { overlap_minutes, expected_hint };
//  4) yeni izleme formu (zamanlama düzenleyicisi nabız sözcükleriyle);
//  5) "Nasıl kullanılır?" kılavuzu (2026-12-25) — sayfa başlığından (yer tutuculu adres, anahtar yok, yanıt tablosu sunucu
//     kodlarıyla) ve Bağlantı sekmesinden (izlemenin gerçek adresi); örnek seçici: telefonda gruplu açılır liste, geniş ekranda
//     grup + örnek düğmeleri, seçim yeniden açılışta hatırlanır;
//  6) "Anahtarı göster" (2026-12-25) — değer yalnız bileşende, depoya / URL'ye yazılmaz, "örneklere yaz" örneği değiştirir,
//     Gizle değeri kaldırır; istek gövdesiz POST.
// Her aşamada: yatay sayfa taşması yok, metin kesilmez, dokunmatikte hedefler ≥ 40 px. API tamamen taklit.
import { test, expect } from '@playwright/test'
import { mockApi, MONITORS } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, json } from './support/gateChecks.js'

const KEY = 'hbk_E2e9vT4rW8yZ7Kp2mQ9vT4rW8yZ7Kp2mQ9x'
const LONG = MONITORS.heartbeat[1].name
const ago = (ms) => new Date(Date.now() - ms).toISOString().slice(0, 19)
const TIMELINE = {
  items: Array.from({ length: 30 }, (_, k) => {
    const outcome = ['on_time', 'on_time', 'late', 'on_time', 'missed', 'failed'][k % 6]
    return {
      expected_at: ago((30 - k) * 3_600_000), deadline_at: ago((30 - k) * 3_600_000 - 300_000), outcome,
      signal_at: outcome === 'missed' ? null : ago((30 - k) * 3_600_000 - 60_000),
      duration_ms: outcome === 'missed' ? null : 184_000, run_id: outcome === 'failed' ? `gece-erp-yedek-${k}-2026-11-26T02:00` : null,
    }
  }),
}

// Anahtarı gösterebilen satırlar (izlemenin kendi takımı): ortak taklitte bu alanlar yok — yalnız gösterme testi ekler.
const REVEALABLE = { ...MONITORS, heartbeat: MONITORS.heartbeat.map((m) => ({ ...m, can_reveal_key: m.has_key === true, key_viewable: true, can_rotate_key: true })) }

async function setup(page, { monitors } = {}) {
  const sink = { rotate: [], reveal: [] }
  await mockApi(page, monitors ? { monitors } : {})
  await page.route((u) => /^\/api\/monitoring\/heartbeat\/\d+\/key\/reveal$/.test(new URL(u).pathname), (route) => {
    const id = Number(new URL(route.request().url()).pathname.split('/')[4])
    sink.reveal.push({ id, method: route.request().method(), body: route.request().postData() || '' })
    return route.fulfill({ status: 200, contentType: 'application/json', headers: { 'Cache-Control': 'no-store' },
      body: JSON.stringify({ success: true, data: { key: KEY, key_hint: 'mQ9x' } }) })
  })
  await page.route((u) => /^\/api\/monitoring\/heartbeat\/\d+\/timeline$/.test(new URL(u).pathname), (route) => route.fulfill(json({ success: true, data: TIMELINE })))
  await page.route((u) => /^\/api\/monitoring\/heartbeat\/\d+\/key$/.test(new URL(u).pathname), async (route) => {
    const id = Number(new URL(route.request().url()).pathname.split('/')[4])
    sink.rotate.push({ id, body: JSON.parse(route.request().postData() || '{}') })
    const row = MONITORS.heartbeat.find((m) => m.id === id)
    return route.fulfill(json({ success: true, data: { key: KEY, key_hint: 'mQ9x', prev_key_expires_at: ago(-3_600_000), data: { ...row, key_hint: 'mQ9x' } } }))
  })
  return sink
}
const storageText = (page) => page.evaluate(() => {
  const all = []
  for (const s of [localStorage, sessionStorage]) for (let i = 0; i < s.length; i++) all.push(s.getItem(s.key(i)) || '')
  return all.join('|')
})

for (const vp of GATE_VIEWPORTS) {
  test.describe(`nabız izleme — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('liste: yedi kart, uzun ad tam, pasif tür, anahtarsız kartta "Anahtar oluştur"', async ({ page }) => {
      await setup(page)
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })   // ilk açılış: tembel sayfa parçası (öteki tür e2e'leri gibi)
      await expect(page.locator('[data-monitor-open]', { hasText: LONG })).toBeVisible()
      await expect(page.locator('[data-slot="hbm-problem"][data-state="LATE"]')).toBeVisible()
      await expect(page.locator('[data-slot="hbm-problem"][data-state="FAILED"]')).toContainText('ORA-01555')
      await expect(page.locator('[data-slot="hbm-create-key"]')).toHaveCount(1)
      await expect(page.getByRole('button', { name: /Check now|Şimdi kontrol/i })).toHaveCount(0)
      await expectLayout(page, '.app-main', { touch: vp.touch, label: `${vp.name} liste` })
    })

    test('ayrıntı: Bağlantı (yer tutuculu örnekler, anahtar yok) ve Zaman çizelgesi', async ({ page }) => {
      await setup(page)
      await page.goto('/?tab=heartbeat&monitor=101&mtab=connection')
      const dlg = page.getByRole('dialog').last()
      await expect(dlg.locator('[data-slot="hbm-conn"]')).toBeVisible({ timeout: 20_000 })
      await expect(dlg).toContainText('/api/public/heartbeat/hb01x7Kp2mQ9vT4rW8yZ')
      await expect(dlg).toContainText('SM_HEARTBEAT_KEY')
      await expect(dlg).toContainText('10.20.30.0/24')
      // Gönderim yöntemleri bloğu (2026-12-25): üç sinyal, isteğe bağlı başlıklar (çalıştırma kimliği), en basit + önerilen örnek
      await expect(dlg.locator('[data-slot="hbm-methods-signals"] li')).toHaveCount(3)
      await expect(dlg.locator('[data-slot="hbm-methods-fields"] [data-field="runId"]')).toContainText(/X-Heartbeat-Run-Id/)
      await expect(dlg.locator('[data-slot="hbm-methods-recommended"]')).toContainText('/api/public/heartbeat/hb01x7Kp2mQ9vT4rW8yZ')
      await expect(dlg.locator('[data-slot="hbm-ex-key-note"]')).toHaveAttribute('data-kind', 'env')
      expect(await page.locator('body').textContent()).not.toContain(KEY)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} bağlantı` })
      await dlg.getByRole('tab', { name: /Zaman çizelgesi|Timeline/ }).click()
      await expect(dlg.locator('[data-slot="hbm-timeline"]')).toHaveAttribute('data-state', 'ok')
      await expect(dlg.locator('[data-slot="hbm-tl-cell"]')).toHaveCount(30)
      await expect(dlg.locator('[data-slot="hbm-tl-row"]').first()).toBeVisible()
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} zaman çizelgesi` })
    })

    test('anahtar yenile → yeni anahtar pencerede gösterilir, kapanınca DOM ve depolamada yok', async ({ page }) => {
      const sink = await setup(page)
      await page.goto('/?tab=heartbeat&monitor=100')
      await page.getByRole('dialog').last().locator('[data-slot="hbm-rotate-open"]').click()
      const rotate = page.locator('[data-slot="hbm-rotate"]')
      await expect(rotate).toHaveAttribute('data-mode', 'rotate')
      await page.getByRole('button', { name: /^(After 1 hour|1 saat sonra)$/ }).click()
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} yenile onayı` })
      await page.locator('[data-slot="hbm-rotate-confirm"]').click()
      const reveal = page.locator('[data-slot="hbm-reveal"]')
      await expect(reveal).toHaveAttribute('data-kind', 'rotated')
      await expect(page.locator('[data-slot="hbm-reveal-key"]')).toContainText(KEY)
      expect(sink.rotate).toEqual([{ id: 100, body: { overlap_minutes: 60, expected_hint: 'k3Qa' } }])
      expect(await storageText(page)).not.toContain(KEY)
      expect(page.url()).not.toContain(KEY)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} anahtar penceresi` })
      // "kaydettim" işaretli değilken Bitti → onay; "Pencereye dön" anahtarı korur
      await page.locator('[data-slot="hbm-reveal-close"]').click()
      await page.getByRole('button', { name: /^(Back to the window|Pencereye dön)$/ }).click()
      await expect(page.locator('[data-slot="hbm-reveal-key"]')).toContainText(KEY)
      await page.getByRole('checkbox', { name: /I copied the key|Anahtarı kopyaladım/ }).click()
      await page.locator('[data-slot="hbm-reveal-close"]').click()
      await expect(reveal).toHaveCount(0)
      expect(await page.locator('body').textContent()).not.toContain(KEY)
      expect(await storageText(page)).not.toContain(KEY)
    })

    test('"Nasıl kullanılır?" kılavuzu: sayfa başlığından yer tutuculu, Bağlantı sekmesinden gerçek adresle', async ({ page }) => {
      await setup(page)
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })
      await page.locator('[data-slot="hbm-guide-open"]').first().click()
      const guide = page.locator('[data-slot="hbm-guide"]')
      await expect(guide).toHaveAttribute('data-mode', 'page', { timeout: 20_000 })   // tembel parça
      await expect(page.locator('[data-slot="hbm-guide-placeholder"]')).toBeVisible()
      await expect(page.locator('[data-slot="hbm-guide-sec"]')).toHaveCount(9)
      await expect(page.locator('[data-slot="hbm-methods-simplest"]')).toContainText('https://<sitemonitor>/api/public/heartbeat/<id>')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} kılavuz` })
      // Yanıtlar bölümü: sunucunun kodları, her satırda ne yapılacağı
      await page.locator('[data-slot="hbm-guide-sec"][data-section="response"] button').first().click()
      const rows = page.locator('[data-slot="hbm-guide-resp"]')
      await expect(rows).toHaveCount(13)
      await expect(page.locator('[data-slot="hbm-guide-resp"][data-code="HEARTBEAT_KEY_IN_URL"]')).toContainText('400')
      // Örnekler bölümü (kılavuz içinde) — hepsi yer tutuculu, anahtar yok
      await page.locator('[data-slot="hbm-guide-sec"][data-section="examples"] button').first().click()
      await expect(page.locator('[data-slot="hbm-guide"] [data-slot="hbm-example-code"]')).toContainText('SM_HEARTBEAT_KEY')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} kılavuz yanıtlar + örnekler` })
      expect(await page.locator('body').textContent()).not.toMatch(/hbk_[A-Za-z0-9]/)
      await page.locator('[data-slot="hbm-guide-close"]').click()
      await expect(guide).toHaveCount(0)
      // İzlemeden açılış: gerçek adres
      await page.goto('/?tab=heartbeat&monitor=101&mtab=connection')
      const dlg = page.getByRole('dialog').last()
      await expect(dlg.locator('[data-slot="hbm-conn"]')).toBeVisible({ timeout: 20_000 })
      await dlg.locator('[data-slot="hbm-conn-guide"]').click()
      await expect(page.locator('[data-slot="hbm-guide"]')).toHaveAttribute('data-mode', 'monitor', { timeout: 20_000 })
      await expect(page.locator('[data-slot="hbm-guide-url"]')).toContainText('/api/public/heartbeat/hb01x7Kp2mQ9vT4rW8yZ')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} kılavuz (izleme)` })
    })

    test('örnek seçici: tüm gruplar, telefonda açılır liste, seçim yeniden açılışta hatırlanır', async ({ page }) => {
      await setup(page)
      await page.goto('/?tab=heartbeat&monitor=101&mtab=connection')
      const dlg = page.getByRole('dialog').last()
      const box = dlg.locator('[data-slot="hbm-examples"]')
      await expect(box).toBeVisible({ timeout: 20_000 })
      await expect(box).toHaveAttribute('data-variant', 'bash')
      if (vp.width < 768) {
        const select = dlg.locator('select[data-slot="hbm-ex-select"], [data-slot="hbm-ex-select"] select').first()
        await expect(select.locator('optgroup')).toHaveCount(4)
        await expect(select.locator('option')).toHaveCount(23)
        await select.selectOption('kubernetes')
      } else {
        await dlg.getByRole('button', { name: /^(Schedulers & CI|Zamanlayıcı ve CI)$/ }).click()
        await dlg.getByRole('button', { name: /^Kubernetes CronJob$/ }).click()
      }
      await expect(box).toHaveAttribute('data-variant', 'kubernetes')
      await expect(dlg.locator('[data-slot="hbm-example-code"]')).toContainText('secretKeyRef')
      await expect(dlg.locator('[data-slot="hbm-ex-key-note"]')).toHaveAttribute('data-kind', 'env')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} örnek seçici` })
      await page.reload()
      await expect(page.getByRole('dialog').last().locator('[data-slot="hbm-examples"]')).toHaveAttribute('data-variant', 'kubernetes', { timeout: 20_000 })
    })

    test('anahtarı göster: değer yalnız bileşende, örneklere yazılabilir, Gizle ile gider', async ({ page }) => {
      const sink = await setup(page, { monitors: REVEALABLE })
      await page.goto('/?tab=heartbeat&monitor=100&mtab=connection')
      const dlg = page.getByRole('dialog').last()
      const section = dlg.locator('[data-slot="hbm-key-reveal"]')
      await expect(section).toHaveAttribute('data-state', 'idle', { timeout: 20_000 })
      await dlg.locator('[data-slot="hbm-key-show"]').click()
      await expect(section).toHaveAttribute('data-state', 'shown')
      await expect(dlg.locator('[data-slot="hbm-key-value"]')).toContainText(KEY)
      expect(sink.reveal).toEqual([{ id: 100, method: 'POST', body: '' }])
      expect(await storageText(page)).not.toContain(KEY)
      expect(page.url()).not.toContain(KEY)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} anahtar gösterildi` })
      // "örneklere yaz": seçili örnek gerçek anahtarı başlıkta taşır (adreste asla)
      await dlg.locator('[data-slot="hbm-key-in-examples"]').click()
      await expect(dlg.locator('[data-slot="hbm-ex-key-note"]')).toHaveAttribute('data-kind', 'embedded')
      await expect(dlg.locator('[data-slot="hbm-example-code"]')).toContainText(`X-Heartbeat-Key: ${KEY}`)
      await dlg.locator('[data-slot="hbm-key-hide"]').click()
      await expect(section).toHaveAttribute('data-state', 'idle')
      await expect(dlg.locator('[data-slot="hbm-ex-key-note"]')).toHaveAttribute('data-kind', 'env')
      expect(await page.locator('body').textContent()).not.toContain(KEY)
      expect(await storageText(page)).not.toContain(KEY)
    })

    test('yeni izleme formu: anahtar notu, nabız sözcükleriyle zamanlama', async ({ page }) => {
      await setup(page)
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })   // ilk açılış: tembel sayfa parçası (öteki tür e2e'leri gibi)
      await page.getByRole('button', { name: /^(New Monitor|Yeni İzleme)$/ }).first().click()
      const form = page.getByRole('dialog').last()
      await expect(form.locator('[data-slot="hbm-form-key-note"]')).toBeVisible()
      await expect(form.locator('[data-slot="hbm-form-guide"]')).toBeVisible()
      await expect(form.locator('[data-slot="dbq-schedule-editor"]')).toHaveAttribute('data-wording', 'heartbeat')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} form` })
    })
  })
}
