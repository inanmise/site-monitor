// Sistem Sağlığı → Kendi kendini izleme (2026-10-11, kullanıcı isteği). Gerçek tarayıcıda 390 (dokunmatik) / 768
// (dokunmatik) / 1280: bölüm en üstte; açılınca kontrol satırları, kanal özeti ve dış izleyici adresi sığar, yatay taşma
// yok, dokunma hedefleri ≥ 40 px; onaylı kritik sorun genel bandı kritiğe çeker. API mock'lu. 2026-10-29 (çok pod R3-3): 8. kontrol
// "Dağıtık kontrol kuyruğu" (ana anahtar kapalıyken uygulanmaz). 2026-10-29 (çok pod R3-4, paket C1): sertifika taraması kontrolü
// parçalı tarama açıkken ek olgular ve uzun bir ayrıntı cümlesi taşır (karar aynı) — sarar, kırpılmaz. 2026-11-13: 9. kontrol
// "Veritabanı doluluğu" (kapasite tanımlı değilken uygulanmaz). 2026-12-24: 10. kontrol "Gece temizliği" (temiz bir gece → tamam).
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'

const now = Date.now()
const iso = (msAgo) => new Date(now - msAgo).toISOString().slice(0, 19)
const C = (key, label, over = {}) => ({ key, label, problem_text: 'Açıklama', default_severity: 'HIGH', status: 'OK', last_result: 'OK',
  severity: null, since: iso(3 * 3_600_000), evaluated_at: iso(30_000), detail: `${label}: ölçüm normal aralıkta.`, facts: {}, ...over })
const WATCHDOG = {
  status: 'DOWN', enabled: true, stale: false, interval_seconds: 60,
  checks: [
    C('sweep_leader', 'Tarama liderliği', { status: 'PROBLEM', last_result: 'PROBLEM', severity: 'CRITICAL', since: iso(12 * 60_000),
      detail: 'Liderlik kirası 8 dk önce doldu ve hiçbir pod devralmadı.', notified_at: iso(11 * 60_000), notified_kind: 'ALERT' }),
    C('monitor_sweep', 'İzleme taramaları', { last_result: 'PROBLEM',
      detail: 'Zamanında kontrol edilmeyen izlemeler (gecikmiş/etkin): http 12/20, keyword 9/11, pagespeed 4/6, scripted 7/9' }),
    C('cert_sweep', 'Sertifika taraması', {
      detail: "Son sertifika sonucu 1 sa önce (sınır 4 sa). Parçalı tarama açık: açık tur 95 sn'dir sürüyor, en eski bekleyen parça 42 sn; son 24 saatte terk edilen tur: 1.",
      facts: { hours_since: 1, limit_hours: 4, chunked: true, chunked_run_age_s: 95, oldest_pending_chunk_s: 42, abandoned_runs_24h: 1 } }),
    C('notifications', 'Bildirim gönderimi'),
    C('push_outbox', 'Push kuyruğu', { detail: "0 push 10 dk'dan uzun süredir gecikmede. Bilgi: bu turu değerlendiren pod'da devre kesici açık.",
      facts: { stuck: 0, circuit_open: true, evaluated_by: 'sitemonitor-prod-7d9f8c6b5d-x2k4p' } }),
    C('database', 'Veritabanı'),
    // Saat uyumu (2026-10-23, çok pod R2b, MP-37c): pod başına fark; uzun pod adı kırpılmaz
    C('clock_skew', 'Saat uyumu', { status: 'PROBLEM', last_result: 'PROBLEM', severity: 'HIGH', since: iso(5 * 60_000),
      detail: "sitemonitor-prod-7d9f8c6b5d-x2k4p pod'unun saati veritabanı saatinden 45,0 sn ileride (uyarı 5 sn, ciddi 30 sn üstü).",
      facts: { pods: [{ pod: 'sitemonitor-prod-7d9f8c6b5d-x2k4p', skew_ms: 45000 },
        { pod: 'sitemonitor-prod-7d9f8c6b5d-uzun-bir-pod-adi-kirpilmamali-q9w8e', skew_ms: -6200 },
        { pod: 'sitemonitor-prod-7d9f8c6b5d-m3n5b', skew_ms: 300 }], max_abs_ms: 45000 } }),
    // Dağıtık kontrol kuyruğu (2026-10-29, çok pod R3-3, paket D1): ana anahtar kapalıyken "uygulanmaz" (sorgu yok)
    C('check_queue', 'Dağıtık kontrol kuyruğu', { last_result: 'NA', detail: 'Uygulanmaz: dağıtık kontroller kapalı (bütün türler tarama liderinde koşar).',
      facts: { reason: 'distributed_off' } }),
    // Veritabanı doluluğu (2026-11-13): kapasite tanımlı değilken "uygulanmaz" (sorgu yok)
    C('db_capacity', 'Veritabanı doluluğu', { last_result: 'NA', detail: 'Uygulanmaz: veritabanı kapasitesi tanımlı değil (Sistem Sağlığı → Veritabanı büyümesi).',
      facts: { reason: 'capacity_unknown' } }),
    // Gece temizliği (2026-12-24): son gerçek saklama çalışması temiz ve 36 saatten yeni → tamam
    C('cleanup', 'Gece temizliği', { detail: 'Son temizlik 7 sa önce; 12480 satır silindi. (sınır 36 sa)',
      facts: { last_run: iso(7 * 3_600_000), hours_since: 7, failed_count: 0, total_deleted: 12480, limit_hours: 36 } }),
  ],
  channels: { email_recipients: 3, push_users: 2, webhook: true, reminder_hours: 6, confirm_checks: 2 },
}

async function mock(page) {
  await mockApi(page)
  await page.route((u) => new URL(u).pathname === '/api/admin/system/watchdog', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: WATCHDOG }),
  }))
}

function overflowIn(sel) {
  const root = document.querySelector(sel)
  if (!root) return ['NO_ROOT']
  const vw = document.documentElement.clientWidth
  const out = []
  for (const el of root.querySelectorAll('*')) {
    const r = el.getBoundingClientRect()
    if (r.width > 1 && r.right > vw + 1) out.push(`${el.tagName.toLowerCase()} ${Math.round(r.right)}`)
    if (out.length > 5) break
  }
  return out
}

function smallTargets(sel) {
  const root = document.querySelector(sel)
  if (!root) return ['NO_ROOT']
  const out = []
  for (const b of root.querySelectorAll('button')) {
    const r = b.getBoundingClientRect()
    if (r.width === 0 || r.height === 0) continue
    if (r.height < 39.5) out.push(`"${(b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 30)}" ${Math.round(r.height)}`)
  }
  return out
}

const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'laptop', width: 1280, height: 800, touch: false },
]

for (const vp of VIEWPORTS) {
  test.describe(`Kendi kendini izleme — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('bölüm en üstte, kritik sorun bandı, satırlar sığar ve kesilmez', async ({ page }) => {
      test.setTimeout(90_000)
      await mock(page)
      await page.goto('/?tab=health&sec=watchdog')
      const sec = page.locator('[data-slot="watchdog-section"]')
      await expect(sec).toHaveAttribute('data-status', 'DOWN', { timeout: 30_000 })
      await expect(page.locator('[data-slot="health-overall"]')).toHaveAttribute('data-level', 'down')
      const sections = await page.locator('[data-section]').evaluateAll((els) => els.map((e) => e.getAttribute('data-section')))
      expect(sections[0]).toBe('watchdog')
      await expect(sec.locator('[data-slot="watchdog-check"]')).toHaveCount(10)
      await expect(sec.locator('[data-key="sweep_leader"]')).toHaveAttribute('data-state', 'problem')
      await expect(sec.locator('[data-key="check_queue"]')).toHaveAttribute('data-state', 'na')
      await expect(sec.locator('[data-key="db_capacity"]')).toHaveAttribute('data-state', 'na')
      await expect(sec.locator('[data-key="cleanup"]')).toHaveAttribute('data-state', 'ok')
      await expect(sec.locator('[data-key="cleanup"]')).toContainText('Gece temizliği')
      await expect(sec.locator('[data-key="cert_sweep"]')).toHaveAttribute('data-state', 'ok')
      await expect(sec.locator('[data-key="cert_sweep"]')).toContainText('Parçalı tarama açık')
      await sec.scrollIntoViewIfNeeded()
      expect(await page.evaluate(overflowIn, '[data-slot="watchdog-section"]'), 'yatay taşma').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="watchdog-section"]'), 'küçük hedef').toEqual([])
      const clipped = await sec.evaluate((root) => [...root.querySelectorAll('[data-slot="watchdog-check"] p, [data-slot="watchdog-check"] [role="heading"]')]
        .filter((n) => n.scrollWidth > n.clientWidth + 1 || getComputedStyle(n).textOverflow === 'ellipsis').map((n) => n.textContent.slice(0, 30)))
      expect(clipped, 'kırpılan metin').toEqual([])
      // Çok pod (R2b): saat uyumu pod rozetleri ve değerlendiren pod satırı — sararak tam, taşmadan
      const skew = sec.locator('[data-key="clock_skew"] [data-slot="watchdog-skew-pods"]')
      await expect(skew.locator('[data-slot="badge"]')).toHaveCount(3)
      await expect(skew.locator('[data-slot="badge"]').first()).toHaveAttribute('data-tone', 'danger')
      const badgeClipped = await skew.evaluate((root) => [...root.querySelectorAll('[data-slot="badge"]')]
        .filter((n) => n.scrollWidth > n.clientWidth + 1 || n.getBoundingClientRect().right > root.getBoundingClientRect().right + 1)
        .map((n) => n.textContent.slice(0, 40)))
      expect(badgeClipped, 'kırpılan pod rozeti').toEqual([])
      await expect(sec.locator('[data-key="push_outbox"] [data-slot="watchdog-evaluated-by"]')).toContainText('sitemonitor-prod-7d9f8c6b5d-x2k4p')
      await expect(sec.locator('[data-slot="watchdog-public-url"]')).toContainText('/api/public/health/watchdog')
      await sec.screenshot({ path: `test-results/watchdog-${vp.name}.png` })
    })
  })
}
