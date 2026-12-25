// MOBİL WEB İNCELEMESİ (2026-12-25) — dokunmatik telefon (390×844), dokunmatik tablet (768×1024) ve dizüstü (1280×900).
//
// mweb-sweep.spec.js izleme detay pencerelerini ve formları ölçer; bu dosya 2026-12-25 uçtan uca incelemesinde bulgu
// çıkan SAYFALARI ve pencereleri aynı ölçüyle (layoutAudit: taşma, kırpılan ad / uzun metin, ≥ 40 px dokunma hedefi —
// yalnız `pointer: coarse` iken) kilitler. Bulguların ortak kökleri:
//   - dokunma boyu telefon vekiliyle (`max-sm:` / `max-md:`) verilmiş → 768 px dokunmatik tablette 24–36 px;
//   - shadcn TabsList'in `group-data-[orientation=horizontal]/tabs:h-9` sınıfı (özgüllük 0,2,0) çağıranın düz `h-11`'ini
//     ezer — yükseklik `!` ya da aynı grup varyantıyla verilmeli;
//   - `flex-1` girdi `flex-col` satırda 30 px'e çöker (`sm:flex-1`); daralan arama kutusu tablette 20 px kalır;
//   - adlar / dosya adları / alan adları `truncate` ile kesiliyordu (`[overflow-wrap:anywhere]` ile sarar);
//   - `truncate` metin taşıyan düğme / akordeon tetiği `min-w-0` almadan kartından taşıp sağda kırpılıyordu;
//   - çok satıra sarılan hap rozet (`rounded-full` + `overflow-hidden`) satır uçlarını köşede kesiyordu (`clippedPills`);
//   - çökme ekranının (ErrorBoundary) "Teknik ayrıntı" ve kopya düğmeleri dokunmatikte 32 px idi.
//
// İZİNLİ İSTİSNALAR (tasarım gereği, gerekçeli — liste yalnız küçülür):
//   - `[line-clamp]` / `truncate.font-mono`: izleme listesi satırındaki hata ve adres özeti (satır tam ayrıntıyı açar),
//     sorun bildirimi başlığı (2 satır, satır detayı açar);
//   - `team-badge` içindeki ad: liste satırında TeamBadge varsayılan kısaltması (rozet tıklanınca takım penceresi açılır);
//   - `span.hidden.truncate`: izleme özeti bölüm açıklaması (md+ tek satır, bölüm açılınca içerik görünür);
//   - `cert-hist-error`: kontrol geçmişi satırının tek satırlık hata özeti ("Ayrıntı" tam metni açar).
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { CERT_DOMAINS, PERMS, mockCertApi } from './support/certMocks.js'
import { checkLayout, settle } from './support/layoutAudit.js'

const VPS = [
  { name: 'telefon', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'dizüstü', width: 1280, height: 900, touch: false },
]

const LIST_CLIP = [/\[line-clamp\]/, /team-badge/, /truncate\.font-mono/, /span\.hidden\.truncate/]

/** Sayfa → izinli kırpmalar. Her biri 2026-12-25 incelemesinde en az bir boyda bulgu verdi. */
const PAGES = [
  { key: 'manualcerts', url: '/?tab=manualcerts' },
  { key: 'monitorchanges', url: '/?tab=monitorchanges' },
  { key: 'monitoring', url: '/?tab=monitoring', allowClip: LIST_CLIP },
  { key: 'domains', url: '/?tab=domains' },
  { key: 'uptime', url: '/?tab=uptime' },
  { key: 'login-issues', url: '/?tab=login-issues', allowClip: [/\[line-clamp\]/] },
  { key: 'weakalgo', url: '/?tab=weakalgo' },
  { key: 'sqlplayground', url: '/?tab=sqlplayground' },
  { key: 'weeklyreports', url: '/?tab=weeklyreports' },
  { key: 'all', url: '/?tab=all' },
  { key: 'settings-userpush', url: '/?tab=settings&sec=userpush' },
  { key: 'settings-ldap', url: '/?tab=settings&sec=ldap' },
  { key: 'settings-storm', url: '/?tab=settings&sec=storm' },
  { key: 'settings-noc', url: '/?tab=settings&sec=noc' },
  { key: 'settings-secrets', url: '/?tab=settings&sec=secrets' },
  { key: 'settings-sysmaint', url: '/?tab=settings&sec=sysmaint' },
  { key: 'settings-certinvreport', url: '/?tab=settings&sec=certinvreport', extra: mockCertInvReport,
    pills: '[data-testid="cir-auto-recipients"] [data-slot="badge"]' },
]

// Aylık sertifika envanteri raporu: ortak mock bu uca nesne yerine [] döndüğü için gerçekçi gövde.
async function mockCertInvReport(page) {
  await page.route((u) => new URL(u).pathname === '/api/admin/system/cert-inventory-report/status', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: {
      enabled: true, recipients: 'pki-ekibi@example.com', extra_recipients: '', cc: '', cron: '0 0 10 * * FRIL',
      next_run: '2026-12-25 10:00', next_runs: ['2026-12-25 10:00', '2027-01-29 10:00'],
      owner_recipients: [{ team: 'Dijital Kanallar ve Ödeme Sistemleri Altyapı Ekibi', email: 'dijital-kanallar-odeme-altyapi@example.com' }],
      teams_without_email: [],
    } }),
  }))
  // Ortak mock'un genel /history dalı kontrol geçmişi zarfı (nesne) döndürür; bu uç gerçek sunucuda dizi döndürür.
  await page.route((u) => new URL(u).pathname === '/api/admin/system/cert-inventory-report/history', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: [] }),
  }))
}

/**
 * Çok satıra sarılan hap rozet (`rounded-full` + `overflow-hidden`) satır uçlarını köşelerde keser — scrollWidth bunu
 * görmez. Bir satırdan yüksek (> 28 px) rozet düz köşeli ya da taşmasız olmalı (ui/badgeWrap.js BADGE_WRAP).
 */
async function clippedPills(page, sel) {
  return page.locator(sel).evaluateAll((els) => els.map((el) => {
    const cs = getComputedStyle(el)
    const h = el.getBoundingClientRect().height
    const hidden = cs.overflowX === 'hidden' || cs.overflowY === 'hidden'
    return h > 28 && hidden && parseFloat(cs.borderTopLeftRadius) >= 12 ? `${Math.round(h)}px ${el.textContent.trim().slice(0, 60)}` : null
  }).filter(Boolean))
}

async function open(page, url) {
  await page.goto(url)
  await page.locator('.app-main').waitFor({ timeout: 20_000 })
  // Tembel bölümler ve listeler gelsin (sabit bekleme: ölçülen şey yerleşim, olay sırası değil).
  await page.waitForTimeout(1500)
  await settle(page)
}

for (const vp of VPS) {
  test.describe(`mweb incelemesi — ${vp.name}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    for (const pg of PAGES) {
      test(pg.key, async ({ page }) => {
        test.setTimeout(60_000)
        await mockApi(page)
        if (pg.extra) await pg.extra(page)
        await open(page, pg.url)
        await checkLayout(page, `${vp.name} ${pg.key}`, '.app-main', { allowClip: pg.allowClip })
        if (pg.pills) {
          await expect(page.locator(pg.pills).first()).toBeVisible()
          expect(await clippedPills(page, pg.pills), 'çok satırlı hap rozet köşeden kırpılıyor').toEqual([])
        }
      })
    }

    test('sertifika penceresi: sekmeler, SSL ve Sağlık', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await page.goto('/?tab=dashboard')
      await page.locator(`[data-slot="card"][data-domain="${CERT_DOMAINS.healthy}"] [data-cert-open]`).first().click({ timeout: 20_000 })
      const box = page.locator('[data-slot="dialog-content"]').first()
      await box.waitFor()
      await page.waitForTimeout(1500)
      const allowClip = [/cert-hist-error/]
      await checkLayout(page, `${vp.name} sertifika SSL`, '[data-slot="dialog-content"]', { allowClip })
      if (vp.width < 640) await box.locator('select[data-slot="cert-modal-section-picker"]').selectOption('health')
      else await box.locator('[role="tablist"]').first().getByRole('tab', { name: /^Health$/ }).click()
      await expect(box.locator('.hlth-refresh')).toBeVisible({ timeout: 15_000 })
      await checkLayout(page, `${vp.name} sertifika Sağlık`, '[data-slot="dialog-content"]', { allowClip })
    })

    test('sorun bildirimi ayrıntısı', async ({ page }) => {
      test.setTimeout(60_000)
      await mockApi(page)
      await open(page, '/?tab=login-issues')
      await page.locator('[data-slot="issue-row"], [data-slot="issue-card"]').first().click()
      await expect(page.locator('[data-slot="issue-detail"]')).toBeVisible({ timeout: 15_000 })
      await page.waitForTimeout(800)
      await checkLayout(page, `${vp.name} sorun ayrıntısı`, '[role="dialog"]', { allowClip: [/\[line-clamp\]/] })
    })

    test('envanter çekmecesi sekmeleri', async ({ page }) => {
      test.setTimeout(60_000)
      await mockApi(page)
      await open(page, '/?tab=domains&domain=api.example.com')
      const tabs = page.locator('[role="dialog"] [role="tablist"]').first()
      await expect(tabs).toBeVisible({ timeout: 15_000 })
      await checkLayout(page, `${vp.name} envanter çekmecesi`, '[role="dialog"]')
      // Sekme şeridi (overflow-x-auto) 40 px sekmeleri dikeyde KESMEZ: TabsList'in temel h-9'u (özgüllük 0,2,0) düz
      // pointer-coarse:h-11'i eziyordu → 40 px sekme 36 px kutuda dikey kaydırma çubuğu / kırpma.
      const fit = await tabs.evaluate((el) => ({ sh: el.scrollHeight, ch: el.clientHeight }))
      expect(fit.sh, 'sekme şeridi dikeyde taşıyor').toBeLessThanOrEqual(fit.ch + 1)
    })

    test('çökme ekranı (hata sınırı): ayrıntı ve kopya düğmeleri', async ({ page }) => {
      test.setTimeout(60_000)
      await mockApi(page)
      // Otomatik çökme bildirimi "gönderildi" — referansın kopya düğmesi (ui/CopyableRef) de ölçülsün.
      await page.route((u) => new URL(u).pathname === '/api/client-error-report', (route) => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, reference: 'ERR-20261225-0001' }),
      }))
      // Kasıtlı çökme: tembel Ayarlar bölümünün modülü (Vite geliştirme sunucusu) çizimde hata atan bir bileşenle değişir —
      // bölümün kendi kodundan bağımsız, her zaman aynı hata sınırı (ui/LazySection → ErrorBoundary) yüzeyi.
      await page.route((u) => new URL(u).pathname.endsWith('/src/components/admin/CertInventoryReportSettings.jsx'), (route) => route.fulfill({
        status: 200, contentType: 'text/javascript',
        body: "export default function E2eCrash() { throw new Error('e2e: kasıtlı çizim hatası') }\n",
      }))
      await open(page, '/?tab=settings&sec=certinvreport')
      const details = page.locator('[data-slot="error-details"]')
      await expect(details).toBeVisible({ timeout: 15_000 })
      await expect(page.getByText('ERR-20261225-0001')).toBeVisible()
      await details.getByRole('button').first().click()
      await expect(details.locator('pre')).toBeVisible()
      await checkLayout(page, `${vp.name} çökme ekranı`, '.app-main')
    })

    test('SQL tablo ayrıntısı penceresi', async ({ page }) => {
      test.setTimeout(60_000)
      await mockApi(page)
      await open(page, '/?tab=sqlplayground')
      // Telefonda şema ayrı sekmede, tablette editör başlığındaki 'Schema' düğmesinin açtığı panelde, genişte yan sütunda.
      const schemaTab = page.getByRole('tab', { name: /^Schema/ })
      const schemaBtn = page.getByRole('button', { name: 'Schema', exact: true })
      if (await schemaTab.count()) await schemaTab.first().click()
      else if (await schemaBtn.count()) await schemaBtn.first().click()
      await page.getByRole('button', { name: / — Table details$/ }).first().click({ timeout: 15_000 })
      await expect(page.locator('[data-testid="table-details"]')).toBeVisible({ timeout: 15_000 })
      await page.waitForTimeout(500)
      await checkLayout(page, `${vp.name} SQL tablo ayrıntısı`, '[role="dialog"]')
    })
  })
}
