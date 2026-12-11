// Nöbet Rutinleri — görev kalite kuralları (paket A, 2026-12-11) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280.
// Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); kalite alanları bu dosyadaki kancalarla eklenir
// (her rutin yanıtındaki görev maddeleri kalite tanımıyla süslenir, kalite uçları burada yanıtlanır).
//  1) Ölçüm zorunlu görev: kutuya tık paneli açar; değersiz işaret istek GÖNDERMEZ, alan altında hata; aralık dışı değer
//     uyarı verir, işaret gider, satırda "aralık dışında" rozeti; önerilen sorun hazır doldurulmuş notla açılır.
//  2) Alt adımlar tek tek işaretlenir (istek gövdesi), talimat güvenli çizilir.
//  3) Sistem doğrulaması: koşul tutan sayaçta "Sistem doğruladı — onayla" → `verify: true` ile işaret.
//  4) Kanıt isteyen görev: not yokken "Yapıldı" kapalı.
//  Her adımda taşma / kırpma / ≥ 40 px dokunma hedefi denetimi. Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'
import { mockOncallRoutines, OR_TEAM_ID, OR_NOW } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

const QUALITY = Object.freeze({
  't-disk': {
    measure: { type: 'number', unit: 'ms', min: 0, max: 100, required: true },
    instructions: '# Nasıl yapılır\n- Grafana **kuyruk gecikmesi** panosunu açın\n- <img src=x onerror=alert(1)> metin kalır\n- [Pano](https://grafana.example.internal/d/q)',
    steps: [{ id: 'p-a', text: 'Panoyu aç ve son 1 saati seç' }, { id: 'p-b', text: 'En yüksek gecikmeyi not et' }],
  },
  't-alarm': { verify: { signal: 'open_alerts', op: 'lte', value: 5 } },
  't-yedek': { evidence: 'note', four_eyes: true },
})

/** Kalite süslemesi + kalite uçları (kanca). */
function qualityHooks(st) {
  const extra = new Map()          // `${kind}:${pk}:${task}` → { measure_value, measure_alert, steps_done, verified_* }
  const seen = new Map()           // son görülen madde (adım / onay yanıtı için)
  const keyOf = (it) => `${it.period_kind}:${it.period_key}:${it.task_id}`
  const decorate = (node) => {
    if (Array.isArray(node)) { node.forEach(decorate); return }
    if (!node || typeof node !== 'object') return
    if (typeof node.task_id === 'string' && typeof node.period_kind === 'string' && QUALITY[node.task_id]) {
      node.quality = JSON.parse(JSON.stringify(QUALITY[node.task_id]))
      Object.assign(node, { steps_done: {}, evidence_images: [] }, extra.get(keyOf(node)) || {})
      seen.set(keyOf(node), JSON.parse(JSON.stringify(node)))
    }
    for (const v of Object.values(node)) decorate(v)
  }
  st.hooks.push(async (ctx) => {
    const orig = ctx.route.fulfill.bind(ctx.route)
    ctx.route.fulfill = (opts) => {
      if (opts?.contentType === 'application/json' && typeof opts.body === 'string') {
        try { const b = JSON.parse(opts.body); decorate(b); return orig({ ...opts, body: JSON.stringify(b) }) } catch { /* düz geç */ }
      }
      return orig(opts)
    }
    const p = ctx.path
    const b = ctx.body || {}
    const k = `${b.period_kind}:${b.period_key}:${b.task_id}`
    if (p.endsWith('/items/state') && ctx.method === 'POST' && QUALITY[b.task_id]) {
      const q = QUALITY[b.task_id]
      if (b.state === 'DONE') {
        if (q.measure?.required && (b.measure_value == null || b.measure_value === '')) {
          { await ctx.fail(400, 'VALIDATION_FAILED', 'Bu görev için ölçüm girmek zorunlu.', { field: 'measure_value' }); return true }
        }
        const cur = seen.get(k)
        if (q.evidence === 'note' && !(cur?.note || '').trim()) {
          { await ctx.fail(409, 'EVIDENCE_REQUIRED', 'Bu görev kanıt istiyor, not ekleyin.'); return true }
        }
        const ex = { ...(extra.get(k) || {}) }
        if (q.measure && b.measure_value != null) {
          const n = Number(String(b.measure_value).replace(',', '.'))
          ex.measure_value = String(n)
          ex.measure_alert = n < q.measure.min || n > q.measure.max
        }
        if (b.verify === true) { ex.verified_signal = q.verify.signal; ex.verified_value = 3 }
        extra.set(k, ex)
      } else {
        const ex = { ...(extra.get(k) || {}) }
        delete ex.measure_value; delete ex.measure_alert; delete ex.verified_signal; delete ex.verified_value
        extra.set(k, ex)
      }
      return false
    }
    if (p.endsWith('/items/step') && ctx.method === 'POST') {
      const ex = { ...(extra.get(k) || {}) }
      const done = { ...(ex.steps_done || {}) }
      if (b.checked) done[b.step_id] = { by_name: 'Demo Kullanıcı', at: OR_NOW }
      else delete done[b.step_id]
      ex.steps_done = done
      extra.set(k, ex)
      const item = { ...(seen.get(k) || {}), ...ex }
      { await ctx.ok({ item }); return true }
    }
    return false
  })
}

async function openRoutines(page) {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      sessionStorage.setItem('sm.gaps.prompted', 'demo')
    } catch { /* yoksay */ }
  })
  await mockApi(page)
  const st = await mockOncallRoutines(page)
  qualityHooks(st)
  await page.goto('/?tab=oncallroutines')
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

const row = (page, taskId) => page.locator(`[data-slot="or-task"][data-key="DAY:2026-11-26:${taskId}"]`)

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri kalite kuralları — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('ölçüm, alt adım, sistem doğrulaması, kanıt', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page)
      const stateReqs = () => st.requests.filter((r) => r.method === 'POST' && r.path.endsWith('/items/state'))

      // 1) Ölçüm zorunlu görev: kutu paneli açar
      const disk = row(page, 't-disk')
      await expect(disk).toBeVisible()
      await disk.locator('[data-slot="or-task-check"]').click()
      const panel = disk.locator('[data-slot="or-quality-panel"]')
      await expect(panel).toBeVisible()
      // Talimat güvenli: <img> çizilmez, tek bağlantı https
      await expect(panel.locator('img')).toHaveCount(0)
      await expect(panel.locator('a[href="https://grafana.example.internal/d/q"]')).toHaveCount(1)
      await checkLayout(page, `quality panel ${vp.name}`, '[data-slot="or-page"]')

      const before = stateReqs().length
      await panel.locator('[data-slot="or-q-done"]').click()
      await expect(panel.getByRole('alert')).toHaveText(tx('or.q.measureRequired'))
      expect(stateReqs().length).toBe(before)

      // 2) Alt adım
      await panel.locator('[data-slot="or-q-step"][data-step="p-a"] button[role="checkbox"]').click()
      await expect.poll(() => st.requests.filter((r) => r.path.endsWith('/items/step')).length).toBe(1)
      const stepReq = st.requests.find((r) => r.path.endsWith('/items/step'))
      expect(stepReq.body).toMatchObject({ task_id: 't-disk', step_id: 'p-a', checked: true })
      await expect(panel.locator('[data-slot="or-q-step"][data-step="p-a"]')).toHaveAttribute('data-checked', 'true')

      // Aralık dışı değer → uyarı, işaret gider
      await panel.locator('[data-field="measure_value"] input').fill('150')
      await expect(panel.locator('[data-slot="or-q-alert-preview"]')).toBeVisible()
      await panel.locator('[data-slot="or-q-done"]').click()
      await expect.poll(() => stateReqs().length).toBe(before + 1)
      expect(stateReqs().at(-1).body).toMatchObject({ task_id: 't-disk', state: 'DONE', measure_value: '150' })
      await expect(disk).toHaveAttribute('data-state', 'DONE')
      await expect(disk.locator('[data-slot="or-q-measure"]')).toHaveAttribute('data-alert', 'true')

      // Önerilen sorun hazır notla
      await disk.locator('[data-slot="or-task-quality-toggle"]').click()
      await disk.locator('[data-slot="or-q-alert-problem"]').click()
      await expect(disk.locator('[data-slot="or-problem-note"]')).toHaveValue(/150 ms/)
      await checkLayout(page, `problem from alert ${vp.name}`, '[data-slot="or-page"]')
      await disk.locator('[data-slot="or-problem-cancel"]').click()
      await page.getByRole('button', { name: tx('or.prob.discardConfirm') }).click()
      await expect(disk.locator('[data-slot="or-problem-composer"]')).toHaveCount(0)

      // 3) Sistem doğrulaması
      const alarm = row(page, 't-alarm')
      await alarm.locator('[data-slot="or-task-quality-toggle"]').click()
      const verify = alarm.locator('[data-slot="or-q-verify"]')
      await expect(verify).toHaveAttribute('data-state', 'met')
      await alarm.locator('[data-slot="or-q-verify-done"]').click()
      await expect.poll(() => stateReqs().at(-1)?.body?.task_id).toBe('t-alarm')
      expect(stateReqs().at(-1).body).toMatchObject({ state: 'DONE', verify: true })
      await expect(alarm.locator('[data-slot="or-q-verified"]')).toBeVisible()

      // 4) Kanıt isteyen görev: not yokken düğme kapalı
      const yedek = row(page, 't-yedek')
      await yedek.locator('[data-slot="or-task-check"]').click()
      const yp = yedek.locator('[data-slot="or-quality-panel"]')
      await expect(yp).toBeVisible()
      await expect(yp.locator('[data-slot="or-q-done"]')).toBeDisabled()
      await expect(yp.locator('[data-slot="or-q-evidence"]')).toHaveAttribute('data-ok', 'false')
      await checkLayout(page, `evidence panel ${vp.name}`, '[data-slot="or-page"]')

      await page.screenshot({ path: test.info().outputPath(`or-quality-${vp.name}.png`), fullPage: true })
    })
  })
}
