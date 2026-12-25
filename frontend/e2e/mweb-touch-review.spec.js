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
import { INVENTORY, UPTIME, mockApi } from './support/monitorMocks.js'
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

// ── Grup / etiket çiplerinin dokunma alanı (2026-12-25 inceleme bulgusu) ─────────────────────────────────────────────
// Çipler (Durum İzleme kart meta satırı, envanter kartı ve tablo alan adı hücresi) görünürde küçük kalır; dokunmatikte
// görünmez `::after` ile 40 px'e büyür. Bu alan komşuya taşmamalı: sarılan ikinci çip satırına, üstteki alan adı
// bağlantısına ya da kart başlığına binerse bağlantının alt kenarına dokunan kullanıcı çekmece / ayrıntı yerine etiket
// süzgecini açar. Ölçü: her çipin vuruş alanı (kutu ∪ ::after) ≥ 40 px; başka çipin vuruş alanıyla ve kapsamdaki başka
// bir hedefin (bağlantı, başlık, düğme, anahtar) kutusuyla kesişmez. Geniş dokunmatik ekran (1280, iPad yatay) envanteri
// TABLO olarak çizer — alan adı hücresi ancak orada ölçülür. İnce imleçte (fare) ::after yoktur, düzen değişmez.
const CHIP_VPS = [...VPS, { name: 'geniş dokunmatik', width: 1280, height: 900, touch: true }]
const LONG_GROUP = 'Dijital Kanallar ve Ödeme Sistemleri'
const LONG_TAGS = 'prod,web,odeme-sistemleri,kritik-musteri-yuzu,dmz-katmani,netscaler-vip,kurumsal-portal,yedek-bolge-2'

/** Tarayıcıda: kapsam başına çip vuruş alanı raporu — { scopes, chips, wrapped, small[], overlaps[], afterAt[] }. */
function chipHitReport({ scope, chip, near }) {
  const coarse = matchMedia('(pointer: coarse)').matches
  const box = (el) => { const b = el.getBoundingClientRect(); return { top: b.top, bottom: b.bottom, left: b.left, right: b.right } }
  // ::after mutlak konumlu ve çipe göre (çip `relative`): üst/sol kenar = çipin dolgu kutusu + top/left + margin.
  const after = (el) => {
    const af = getComputedStyle(el, '::after')
    if (af.position !== 'absolute' || af.content === 'none' || af.display === 'none') return null
    const b = el.getBoundingClientRect()
    const top = b.top + el.clientTop + (parseFloat(af.top) || 0) + (parseFloat(af.marginTop) || 0)
    const left = b.left + el.clientLeft + (parseFloat(af.left) || 0) + (parseFloat(af.marginLeft) || 0)
    return { top, bottom: top + (parseFloat(af.height) || 0), left, right: left + (parseFloat(af.width) || 0) }
  }
  const hit = (el) => {
    const b = box(el); const a = after(el)
    return a ? { top: Math.min(b.top, a.top), bottom: Math.max(b.bottom, a.bottom), left: Math.min(b.left, a.left), right: Math.max(b.right, a.right) } : b
  }
  // Komşu hedefin kendi küçük dokunma alanı (ör. kişiler düğmesinin ::after'ı) da sayılır; kartı kaplayan "stretched"
  // ::after (başlık düğmesinin kart geneli tıklama katmanı, çiplerin ALTINDA) sayılmaz — 80 px'ten uzun olanlar dışarıda.
  const otherHit = (el) => {
    const a = getComputedStyle(el).position !== 'static' ? after(el) : null
    return a && a.bottom - a.top <= 80 ? hit(el) : box(el)
  }
  const shown = (el) => { const r = el.getBoundingClientRect(); return r.width > 1 && r.height > 1 && getComputedStyle(el).visibility !== 'hidden' }
  const overlapY = (a, b) => Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top)
  const overlapX = (a, b) => Math.min(a.right, b.right) - Math.max(a.left, b.left)
  const label = (el) => (el.getAttribute('aria-label') || el.textContent || '').trim().slice(0, 32)
  const out = { scopes: 0, chips: 0, wrapped: 0, small: [], overlaps: [], afterAt: [] }
  for (const root of document.querySelectorAll(scope)) {
    const chips = [...root.querySelectorAll(chip)].filter(shown)
    if (!chips.length) continue
    out.scopes++
    if (new Set(chips.map((c) => Math.round(c.getBoundingClientRect().top))).size > 1) out.wrapped++
    const others = [...root.querySelectorAll(near)].filter((el) => shown(el) && !chips.some((c) => c === el || c.contains(el) || el.contains(c)))
    chips.forEach((c, i) => {
      out.chips++
      const h = hit(c)
      if (after(c)) out.afterAt.push(label(c))
      if (coarse && h.bottom - h.top < 39.5) out.small.push(`${label(c)} ${Math.round(h.bottom - h.top)}px`)
      chips.slice(i + 1).forEach((o) => {
        const ho = hit(o)
        if (overlapY(h, ho) > 0.5 && overlapX(h, ho) > 0.5) out.overlaps.push(`çip "${label(c)}" ↔ çip "${label(o)}" ${Math.round(overlapY(h, ho))}px`)
      })
      for (const o of others) {
        const bo = otherHit(o)
        if (overlapY(h, bo) > 0.5 && overlapX(h, bo) > 0.5) out.overlaps.push(`çip "${label(c)}" → "${label(o)}" ${Math.round(overlapY(h, bo))}px`)
      }
    })
  }
  return out
}

const NEAR = 'button, a[href], [role="button"], [role="switch"], [role="checkbox"], [role="tab"]'

async function expectChipHits(page, label, args, vp) {
  await settle(page)
  const res = await page.evaluate(chipHitReport, args)
  expect(res.scopes, `${label}: çip içeren kapsam yok`).toBeGreaterThan(0)
  expect(res.wrapped, `${label}: hiçbir kapsamda çipler iki satıra sarılmadı (ölçüm boş)`).toBeGreaterThan(0)
  expect(res.overlaps, `${label}: çip vuruş alanı komşuya biniyor`).toEqual([])
  if (vp.touch) expect(res.small, `${label}: çip vuruş alanı 40 px altında`).toEqual([])
  else expect(res.afterAt, `${label}: ince imleçte çipte ::after vuruş alanı olmamalı`).toEqual([])
}

for (const vp of CHIP_VPS) {
  test.describe(`mweb incelemesi — çip vuruş alanı — ${vp.name}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('Durum İzleme kartı: grup / etiket çipleri başlığa ve birbirine binmez', async ({ page }) => {
      test.setTimeout(60_000)
      await mockApi(page)
      const items = UPTIME.map((x) => ({ ...x, group_name: LONG_GROUP, tags: LONG_TAGS }))
      await page.route((u) => new URL(u).pathname === '/api/monitoring/uptime/overview', (route) => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: items }),
      }))
      await open(page, '/?tab=uptime')
      await expect(page.locator('[data-slot="card-tag"]').first()).toBeVisible({ timeout: 15_000 })
      await expectChipHits(page, `${vp.name} Durum İzleme`, { scope: '[data-slot="card"]', chip: '[data-slot="card-tag"], [data-slot="card-group"]', near: NEAR }, vp)
    })

    test('Envanter: grup / etiket çipleri alan adı bağlantısına ve birbirine binmez', async ({ page }) => {
      test.setTimeout(60_000)
      await mockApi(page)
      // Satırların yarısında açıklama yok: tabloda çip satırı doğrudan alan adı bağlantısının altına gelir.
      const rows = INVENTORY.map((r, i) => ({ ...r, group_name: LONG_GROUP, tags: LONG_TAGS, description: i % 2 ? '' : r.description }))
      await page.route((u) => new URL(u).pathname === '/api/admin/inventory', (route) => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: rows.filter((r) => r.team_id !== 2), scope: 'mine', visible_to_all: true }),
      }))
      await open(page, '/?tab=domains')
      await expect(page.locator('[data-inv-tag]').first()).toBeVisible({ timeout: 15_000 })
      await expectChipHits(page, `${vp.name} envanter`, { scope: '[data-inv-card], tbody tr', chip: '[data-inv-tag], [data-inv-group]', near: NEAR }, vp)
    })
  })
}
