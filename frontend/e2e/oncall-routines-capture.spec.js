// Nöbet rutini sorun görselleri kanal raporu gibi (2026-12-03) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280.
// Rutin uçları DURUMLU sahte sunucuyla (`support/oncallRoutineMocks.js`); yüklenen görselin çok parçalı gövdesi yakalanıp
// PNG'si çözülür.
//  1) Kayıtlı sorun: üç eşit düğme aynı sırada (Görsel yükle · Ekrandan al · Panodan yapıştır; telefonda ekrandan alma yok),
//     alana Ctrl/⌘+V (yapıştırma olayı) → yükleme `sorun-pano-…`; (≥ 768) "Ekrandan al" → sahte ekran paylaşımı (renk bloklu
//     tuvalin akışı) → bölge sürükle → yüklenen PNG'nin ölçüsü seçimle aynı, blok renkleri kaynaktaki gibi; ikinci basış
//     seçici AÇMAZ; "Ekran paylaşımı açık" çipi + Durdur akışı kapatır; görsel sil → "Geri al" aynı baytları yeniden yükler.
//  2) (≥ 768) Sıralı doldur: anahtar kapalıyken pencereye yapıştırma bir şey yüklemez; açınca hedef yok iletisi; karta
//     tıklayınca o sorun hedef olur ve pencere düzeyinde yapıştırma ona yüklenir; yeni sorun kutusu açıkken kutuya kuyruklanır.
//     Yazma kutusunda da aynı üç düğme.
//  3) (≥ 768) Görsel paneli: ayrı pencere (520 px, kenar çubuğu yok), açık sorun ve görsel alanı; panelde yükleme ana
//     pencereye sayfa yenilenmeden yansır, ana penceredeki yükleme panele; "Ana pencerede aç" ana pencerede kaydedilmemiş iş
//     varken açmaz (iki pencerede de söylenir), yokken günü uygulama İÇİNDE açar (sayfa yeniden yüklenmez).
// Her adımda: sayfa yatay kaymaz, metin kırpılmaz, dokunmatikte hedefler ≥ 40 px (layoutAudit). Tam sayfa görüntüsü EN SONDA
// alınır (fullPage görüntüsü Chromium'un dokunmatik öykünmesini sıfırlar).
import { test, expect } from '@playwright/test'
import zlib from 'node:zlib'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'
import { mockOncallRoutines, orPng, OR_TEAM_ID, OR_TODAY, OR_NOW } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const PROBLEMS = '[data-slot="or-problems"]'
const API = '/api/oncall-routines'
const PROBLEM_ID = 901

/** EN sözlükten metin; `{0}` `{1}` … yer tutucuları sırayla doldurulur. Anahtar yoksa test hemen düşer. */
function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

// Ekrandan görsel alma: sahte ekran paylaşımı = renk bloklu bir tuvalin akışı (kanal raporu e2e'siyle aynı yöntem). Bloklar
// 200 × 150 kaynak pikseli; renk sırası (bx + by × 3) % 6 — video çözümünün renk dönüşümüne dayanıklı orta tonlar.
const CAP_W = 1600
const CAP_H = 900
const CAP_BW = 200
const CAP_BH = 150
const CAP_COLORS = [[200, 60, 60], [60, 160, 80], [50, 90, 200], [230, 200, 60], [150, 80, 180], [40, 170, 170]]
async function mockDisplayCapture(target) {
  await target.addInitScript(({ W, H, BW, BH, COLORS }) => {
    window.__capCalls = 0
    window.__capStopped = false
    const md = navigator.mediaDevices || {}
    if (!navigator.mediaDevices) Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: md })
    md.getDisplayMedia = async () => {
      window.__capCalls++
      const c = document.createElement('canvas')
      c.width = W
      c.height = H
      const ctx = c.getContext('2d')
      const paint = () => {
        for (let by = 0; by * BH < H; by++) {
          for (let bx = 0; bx * BW < W; bx++) {
            const [r, g, b] = COLORS[(bx + by * 3) % COLORS.length]
            ctx.fillStyle = `rgb(${r}, ${g}, ${b})`
            ctx.fillRect(bx * BW, by * BH, BW, BH)
          }
        }
      }
      paint()
      const stream = c.captureStream(10)
      // Durağan tuval yeni kare üretmez: akış canlı kalsın diye aynı içerik yeniden boyanır
      const timer = setInterval(paint, 100)
      for (const tr of stream.getTracks()) {
        const stop = tr.stop.bind(tr)
        tr.stop = () => { window.__capStopped = true; clearInterval(timer); stop() }
      }
      return stream
    }
  }, { W: CAP_W, H: CAP_H, BW: CAP_BW, BH: CAP_BH, COLORS: CAP_COLORS })
}

// Çok parçalı yükleme gövdesindeki PNG'yi çözer (8 bit RGB / RGBA, taramasız; beş satır süzgeci)
function decodePng(body) {
  const i = body.indexOf(Buffer.from([0x89, 0x50, 0x4e, 0x47]))
  if (i < 0) return null
  let o = i + 8
  let w = 0, h = 0, ct = -1
  const idat = []
  for (let guard = 0; guard < 100000 && o + 8 <= body.length; guard++) {
    const len = body.readUInt32BE(o)
    const type = body.toString('ascii', o + 4, o + 8)
    const data = body.subarray(o + 8, o + 8 + len)
    if (type === 'IHDR') {
      w = data.readUInt32BE(0); h = data.readUInt32BE(4); ct = data[9]
      if (data[8] !== 8 || data[12] !== 0) return null
    } else if (type === 'IDAT') idat.push(data)
    else if (type === 'IEND') break
    o += 12 + len
  }
  const bpp = ct === 6 ? 4 : ct === 2 ? 3 : 0
  if (!bpp) return null
  const raw = zlib.inflateSync(Buffer.concat(idat))
  const stride = w * bpp
  const out = Buffer.alloc(stride * h)
  let prev = Buffer.alloc(stride)
  for (let y = 0; y < h; y++) {
    const f = raw[y * (stride + 1)]
    const line = raw.subarray(y * (stride + 1) + 1, (y + 1) * (stride + 1))
    const cur = out.subarray(y * stride, (y + 1) * stride)
    for (let x = 0; x < stride; x++) {
      const a = x >= bpp ? cur[x - bpp] : 0
      const b = prev[x]
      const c = x >= bpp ? prev[x - bpp] : 0
      let v = line[x]
      if (f === 1) v += a
      else if (f === 2) v += b
      else if (f === 3) v += (a + b) >> 1
      else if (f === 4) {
        const p = a + b - c
        const pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c)
        v += pa <= pb && pa <= pc ? a : pb <= pc ? b : c
      }
      cur[x] = v & 0xff
    }
    prev = cur
  }
  return { w, h, px: (x, y) => Array.from(out.subarray((y * w + x) * bpp, (y * w + x) * bpp + 3)) }
}

/** Hedefe PNG panosu yapıştırır (tarayıcının kendi `paste` olayı). */
async function pastePng(target, png, name = 'image.png') {
  await target.evaluate((node, [b64, fname]) => {
    const bin = atob(b64)
    const bytes = new Uint8Array(bin.length)
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
    const dt = new DataTransfer()
    dt.items.add(new File([bytes], fname, { type: 'image/png' }))
    node.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }))
  }, [png.toString('base64'), name])
}

/**
 * Saat sabit (İstanbul 11:41), dil İngilizce, rehber kapalı. Sahte API'ler BAĞLAMA kurulur (Görsel paneli penceresi de
 * aynı yanıtları alır); yüklenen görsellerin ham gövdesi `uploads` dizisinde (sorun kimliğiyle).
 */
async function boot(page, context) {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await context.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      localStorage.setItem('sm.or.guide', 'closed')
      localStorage.setItem('sm.or.guide:demo', 'closed')
    } catch { /* depolama yok */ }
  })
  await mockDisplayCapture(context)
  await mockApi(context)
  const uploads = []
  const st = await mockOncallRoutines(context, {
    hooks: [async ({ method, path, route }) => {
      const m = /^\/problems\/(\d+)\/images$/.exec(path)
      if (m && method === 'POST') uploads.push({ problemId: Number(m[1]), body: route.request().postDataBuffer() || Buffer.alloc(0) })
      return false
    }],
  })
  await page.goto('/?tab=oncallroutines')
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return { st, uploads }
}

async function finish(page, st, name) {
  expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

const card = (page, id = PROBLEM_ID) => page.locator(`[data-slot="or-problem"][data-id="${id}"]`)
const imagesOf = (scope) => scope.locator('[data-slot="or-problem-images"]')
const filenameOf = (body) => /filename="([^"]+)"/.exec(body.toString('latin1'))?.[1] || null

/** Eylem düğmeleri: sıra, eşit genişlik / yükseklik, tek satır ya da alt alta, dokunmatikte ≥ 40 px, kabın içinde. */
async function expectEqualActions(scope, expected, vp, label) {
  const main = scope.locator('[data-slot="or-problem-image-main-actions"]').first()
  const info = await main.locator(':scope > button').evaluateAll((els) => els.map((b) => {
    const r = b.getBoundingClientRect()
    return { slot: b.getAttribute('data-slot'), x: r.x, y: r.y, w: r.width, h: r.height }
  }))
  expect(info.map((b) => b.slot), `eylem sırası (${label})`).toEqual(expected)
  const row = info.every((b) => Math.abs(b.y - info[0].y) <= 1)
  const stack = info.every((b) => Math.abs(b.x - info[0].x) <= 1)
  expect(row || stack, `tek satır ya da alt alta (${label})`).toBe(true)
  const box = await main.boundingBox()
  for (let i = 0; i < info.length; i++) {
    expect(Math.abs(info[i].w - info[0].w), `eşit genişlik (${label})`).toBeLessThanOrEqual(1)
    if (row) expect(Math.abs(info[i].h - info[0].h), `eşit yükseklik (${label})`).toBeLessThanOrEqual(1)
    if (vp.touch) expect(info[i].h, `düğme ≥ 40 px (${label})`).toBeGreaterThanOrEqual(39.5)
    expect(info[i].x, `kabın içinde (sol, ${label})`).toBeGreaterThanOrEqual(box.x - 1)
    expect(info[i].x + info[i].w, `kabın içinde (sağ, ${label})`).toBeLessThanOrEqual(box.x + box.width + 1)
  }
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutini sorun görselleri — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('kayıtlı sorun: üç düğme, yapıştır, ekrandan al + kırp (gerçek tuval), Durdur, geri al', async ({ page, context }) => {
      test.setTimeout(180_000)
      const { st, uploads } = await boot(page, context)
      const c = card(page)
      await expect(c).toBeVisible({ timeout: 30_000 })
      const imgs = imagesOf(c)
      await expect(imgs).toHaveAttribute('data-count', '1')
      const desktop = vp.width >= 768
      const expected = desktop
        ? ['or-problem-image-add', 'or-problem-image-snip', 'or-problem-image-paste']
        : ['or-problem-image-add', 'or-problem-image-paste']
      await expect(imgs.locator('[data-slot="or-problem-image-actions"]')).toHaveAttribute('data-count', String(expected.length))
      await expectEqualActions(imgs, expected, vp, 'kayıtlı sorun')
      // Alan bir grup, adı sorunu söyler (ekran okuyucu); telefonda Görsel paneli ve Sıralı doldur yok
      await expect(imgs).toHaveAttribute('role', 'group')
      if (!desktop) {
        await expect(page.locator('[data-slot="or-images-panel-open"]')).toHaveCount(0)
        await expect(page.locator('[data-slot="or-seqfill"]')).toHaveCount(0)
      } else {
        await expect(page.locator('[data-slot="or-images-panel-open"]')).toBeVisible()
        await expect(page.locator('[data-slot="or-seqfill"]')).toHaveAttribute('data-enabled', 'false')
      }
      await checkLayout(page, `problem images ${vp.name}`, PROBLEMS)

      // 1) Ctrl/⌘+V (yapıştırma olayı) — alanın yükleme yolundan, pano adıyla, ölçü aynen
      await pastePng(imgs, orPng(300, 200))
      await expect.poll(() => uploads.length, { timeout: 15_000 }).toBe(1)
      expect(uploads[0].problemId).toBe(PROBLEM_ID)
      expect(filenameOf(uploads[0].body)).toMatch(/^sorun-pano-\d{8}-\d{6}\.png$/)
      expect(decodePng(uploads[0].body)).toMatchObject({ w: 300, h: 200 })
      await expect(imgs).toHaveAttribute('data-count', '2', { timeout: 15_000 })

      if (desktop) {
        // 2) Ekrandan al: ilk basış paylaşımı başlatır, kırpma penceresi açılır; çip ana sayfada
        await imgs.locator('[data-slot="or-problem-image-snip"]').click()
        const dlg = page.locator('[data-slot="te-cap-dialog"]')
        await expect(dlg).toBeVisible({ timeout: 15_000 })
        await expect(page.locator(`${PROBLEMS} [data-slot="te-cap-chip"]`)).toBeVisible()
        const stage = dlg.locator('[data-slot="te-cap-stage"]')
        await expect(stage).toHaveAttribute('data-source', `${CAP_W}x${CAP_H}`)
        await checkLayout(page, `crop dialog ${vp.name}`, '[data-slot="te-cap-dialog"]')
        const sb = await stage.boundingBox()
        await page.mouse.move(sb.x + sb.width * 0.2, sb.y + sb.height * 0.3)
        await page.mouse.down()
        await page.mouse.move(sb.x + sb.width * 0.5, sb.y + sb.height * 0.5, { steps: 6 })
        await page.mouse.move(sb.x + sb.width * 0.7, sb.y + sb.height * 0.8, { steps: 6 })
        await page.mouse.up()
        const [rx, ry, rw, rh] = (await stage.getAttribute('data-rect')).split(',').map(Number)
        expect(rw).toBeGreaterThan(CAP_W * 0.4)
        expect(rh).toBeGreaterThan(CAP_H * 0.4)
        await page.screenshot({ path: test.info().outputPath(`or-cap-dialog-${vp.name}.png`) })
        await dlg.locator('[data-slot="te-cap-confirm"]').click()
        await expect.poll(() => uploads.length, { timeout: 20_000 }).toBe(2)
        await expect(dlg).toHaveCount(0)
        expect(uploads[1].problemId).toBe(PROBLEM_ID)
        expect(filenameOf(uploads[1].body)).toMatch(/^sorun-ekran-\d{8}-\d{6}\.png$/)
        // Yüklenen PNG = seçilen bölge, piksel piksel (ölçek yok); blok merkezlerinin rengi kaynaktaki bloğun rengi
        const img = decodePng(uploads[1].body)
        expect(img, 'yüklenen PNG çözülür').not.toBeNull()
        expect([img.w, img.h]).toEqual([rw, rh])
        let checked = 0
        for (let by = 0; by * CAP_BH < CAP_H; by++) {
          for (let bx = 0; bx * CAP_BW < CAP_W; bx++) {
            const cx = bx * CAP_BW + CAP_BW / 2
            const cy = by * CAP_BH + CAP_BH / 2
            if (cx < rx + 4 || cy < ry + 4 || cx >= rx + rw - 4 || cy >= ry + rh - 4) continue
            const got = img.px(cx - rx, cy - ry)
            const want = CAP_COLORS[(bx + by * 3) % CAP_COLORS.length]
            got.forEach((v, k) => expect(Math.abs(v - want[k]), `blok ${bx},${by} kanal ${k}: ${got} ≠ ${want}`).toBeLessThanOrEqual(14))
            checked++
          }
        }
        expect(checked, 'denetlenen blok').toBeGreaterThanOrEqual(4)
        await expect(imgs).toHaveAttribute('data-count', '3', { timeout: 15_000 })
        // İkinci basış seçici AÇMADAN o anki kareyi alır; Vazgeç hiçbir şey yüklemez
        await imgs.locator('[data-slot="or-problem-image-snip"]').click()
        await expect(dlg).toBeVisible()
        expect(await page.evaluate(() => window.__capCalls)).toBe(1)
        await dlg.locator('[data-slot="te-cap-cancel"]').click()
        await expect(dlg).toHaveCount(0)
        expect(uploads).toHaveLength(2)
        await checkLayout(page, `problem images + chip ${vp.name}`, PROBLEMS)
        await page.locator(PROBLEMS).screenshot({ path: test.info().outputPath(`or-cap-problems-${vp.name}.png`) })
        // Durdur: akışın izleri kapanır, çip kalkar
        await page.locator(`${PROBLEMS} [data-slot="te-cap-stop"]`).click()
        await expect(page.locator(`${PROBLEMS} [data-slot="te-cap-chip"]`)).toHaveCount(0)
        expect(await page.evaluate(() => window.__capStopped)).toBe(true)
      }

      // 3) Görsel sil → "Geri al" aynı baytları yeniden yükler (silmeden ÖNCE okunur)
      const before = await imgs.getAttribute('data-count')
      const firstId = await imgs.locator('[data-slot="or-problem-image"]').first().getAttribute('data-image-id')
      await imgs.locator('[data-slot="or-problem-image-delete"]').first().click()
      await page.getByRole('button', { name: tx('or.prob.imgDeleteConfirm') }).click()
      await expect.poll(() => st.requests.filter((r) => r.method === 'DELETE').length, { timeout: 15_000 }).toBe(1)
      const getIdx = st.requests.findIndex((r) => r.method === 'GET' && r.path === `${API}/problems/${PROBLEM_ID}/images/${firstId}`)
      const delIdx = st.requests.findIndex((r) => r.method === 'DELETE')
      expect(getIdx, 'baytlar silmeden önce okunur').toBeGreaterThanOrEqual(0)
      expect(getIdx).toBeLessThan(delIdx)
      await expect(imgs).toHaveAttribute('data-count', String(Number(before) - 1), { timeout: 15_000 })
      const undo = page.locator('[data-slot="toast-action"]').filter({ hasText: tx('te.undo.action') })
      await expect(undo).toBeVisible({ timeout: 10_000 })
      if (vp.touch) expect((await undo.boundingBox()).height, 'Geri al ≥ 40 px').toBeGreaterThanOrEqual(39.5)
      const n = uploads.length
      await undo.click()
      await expect.poll(() => uploads.length, { timeout: 15_000 }).toBe(n + 1)
      expect(decodePng(uploads[n].body)).toMatchObject({ w: 64, h: 48 })
      await expect(imgs).toHaveAttribute('data-count', before, { timeout: 15_000 })

      await checkLayout(page, `problem images done ${vp.name}`, PROBLEMS)
      await finish(page, st, `or-cap-${vp.name}`)
    })

    test('sıralı doldur ve yazma kutusu: hedef karta / kutuya pencere düzeyinde yapıştırma', async ({ page, context }) => {
      test.skip(vp.width < 768, 'Sıralı doldur masaüstüne özgü (telefonda yok — ilk testte doğrulandı)')
      test.setTimeout(150_000)
      const { st, uploads } = await boot(page, context)
      const c = card(page)
      await expect(c).toBeVisible({ timeout: 30_000 })
      const bar = page.locator('[data-slot="or-seqfill"]')
      await expect(bar).toHaveAttribute('data-enabled', 'false')

      // Kapalıyken pencereye yapıştırma hiçbir şey yüklemez
      await pastePng(page.locator('body'), orPng(120, 90))
      await page.waitForTimeout(500)
      expect(uploads).toHaveLength(0)

      // Aç: hedef yokken söyler
      await page.locator('#or-seqfill').click()
      await expect(bar).toHaveAttribute('data-enabled', 'true')
      await expect(bar.locator('[data-slot="or-seqfill-next"]')).toHaveText(tx('or.seq.noTarget'))
      await pastePng(page.locator('body'), orPng(120, 90))
      await expect(bar.locator('[data-slot="or-seqfill-msg"]')).not.toHaveText('')
      expect(uploads).toHaveLength(0)

      // Karta tıkla → o sorun hedef; pencere düzeyinde yapıştırma ona yüklenir
      await c.locator('[data-slot="or-problem-note-text"]').click()
      await expect(bar.locator('[data-slot="or-seqfill-next"]')).toHaveAttribute('data-target', `problem:${PROBLEM_ID}`)
      await expect(bar.locator('[data-slot="or-seqfill-next"]')).toHaveAttribute('data-room', '3')
      await pastePng(page.locator('body'), orPng(120, 90))
      await expect.poll(() => uploads.length, { timeout: 15_000 }).toBe(1)
      expect(uploads[0].problemId).toBe(PROBLEM_ID)
      await expect(imagesOf(c)).toHaveAttribute('data-count', '2', { timeout: 15_000 })
      await expect(bar.locator('[data-slot="or-seqfill-next"]')).toHaveAttribute('data-room', '2')
      await expect(bar.locator('[data-slot="or-seqfill-msg"]')).toContainText(/2/)
      await checkLayout(page, `seqfill ${vp.name}`, PROBLEMS)

      // Yeni sorun kutusu açıkken pencere düzeyinde yapıştırma kutuya kuyruklanır (kayıtta yüklenir); kutuda üç düğme
      await page.locator('[data-slot="or-problem-add-general"]').click()
      const composer = page.locator('[data-slot="or-problem-composer"]')
      await expect(composer).toBeVisible()
      await expectEqualActions(composer, ['or-problem-image-add', 'or-problem-image-snip', 'or-problem-image-paste'], vp, 'yazma kutusu')
      await pastePng(page.locator('body'), orPng(120, 90))
      await expect(composer.locator('[data-slot="or-problem-queued-image"]')).toHaveCount(1, { timeout: 15_000 })
      expect(uploads).toHaveLength(1)
      await checkLayout(page, `composer ${vp.name}`, PROBLEMS)
      await finish(page, st, `or-seqfill-${vp.name}`)
    })

    test('Görsel paneli: ayrı pencere, iki yönlü eşitleme, ana pencerede aç', async ({ page, context }) => {
      test.skip(vp.width < 768, 'Görsel paneli masaüstüne özgü (telefonda düğme yok — ilk testte doğrulandı)')
      test.setTimeout(180_000)
      const { st, uploads } = await boot(page, context)
      const c = card(page)
      await expect(c).toBeVisible({ timeout: 30_000 })
      await page.evaluate(() => { window.__noReload = 'nobet-rutini' })

      const [panel] = await Promise.all([
        context.waitForEvent('page'),
        page.locator('[data-slot="or-images-panel-open"]').click(),
      ])
      await panel.setViewportSize({ width: 520, height: 900 })
      await expect(panel.locator('[data-slot="or-panel"][data-state="ready"]')).toBeVisible({ timeout: 30_000 })
      const pu = new URL(panel.url())
      expect(pu.searchParams.get('or_view')).toBe('images')
      expect(pu.searchParams.get('or_team')).toBe(String(OR_TEAM_ID))
      expect(pu.searchParams.get('or_day')).toBe(OR_TODAY)
      await expect(panel.locator('[data-slot="sidebar"]')).toHaveCount(0)
      await expect(panel).toHaveTitle(new RegExp(tx('meta.page.routineImagesPanel.title')))
      const pp = panel.locator(`[data-slot="or-panel-problem"][data-id="${PROBLEM_ID}"]`)
      await expect(pp).toBeVisible()
      // Panelde de üç düğme (dar pencerede de ekrandan alma var) ve Sıralı doldur
      await expectEqualActions(pp, ['or-problem-image-add', 'or-problem-image-snip', 'or-problem-image-paste'], vp, 'panel')
      await expect(panel.locator('[data-slot="or-seqfill"]')).toBeVisible()
      await checkLayout(panel, `panel ${vp.name}`, '[data-slot="or-panel"]')
      await panel.screenshot({ path: test.info().outputPath(`or-panel-${vp.name}.png`) })

      // Panelde yükleme → ana pencere sayfa yenilenmeden görür
      await pp.locator('input[type="file"]').setInputFiles({ name: 'panel.png', mimeType: 'image/png', buffer: orPng(200, 120) })
      await expect.poll(() => uploads.length, { timeout: 15_000 }).toBe(1)
      expect(uploads[0].problemId).toBe(PROBLEM_ID)
      await expect(imagesOf(pp)).toHaveAttribute('data-count', '2', { timeout: 15_000 })
      await expect(imagesOf(c)).toHaveAttribute('data-count', '2', { timeout: 15_000 })
      expect(await page.evaluate(() => window.__noReload)).toBe('nobet-rutini')

      // Ana pencerede yükleme → panel görür
      await pastePng(imagesOf(c), orPng(90, 60))
      await expect.poll(() => uploads.length, { timeout: 15_000 }).toBe(2)
      await expect(imagesOf(pp)).toHaveAttribute('data-count', '3', { timeout: 15_000 })

      // Panelin "Ana pencerede aç" yanıtları (açan pencerenin kararı): kararı beklemek için, süre geçirmeden
      await panel.evaluate(() => {
        window.__orAcks = []
        window.addEventListener('message', (e) => { if (e.data?.type === 'sm-or-open-day-ack') window.__orAcks.push(e.data.result) })
      })
      const acks = () => panel.evaluate(() => window.__orAcks)

      // Ana pencere ZATEN bu takımın bugününde (adres varsayılan takımı ve bugünü yazmaz — inceleme 2026-12-03): kaydedilmemiş
      // not dursa da "Ana pencerede aç" yalnız öne getirir — "meşgul" denmez, sayfa yeniden bağlanmaz, not kaybolmaz
      await page.locator('[data-slot="or-problem-add-general"]').click()
      const note = page.locator('[data-slot="or-problem-composer"] [data-slot="or-problem-note"]')
      await note.fill('Henüz kaydedilmemiş not')
      await page.evaluate(() => { window.__orPageEl = document.querySelector('[data-slot="or-page"]') })
      await panel.locator('[data-slot="or-panel-main"]').click()
      await expect.poll(acks, { timeout: 10_000 }).toEqual(['opened'])
      await expect(note).toHaveValue('Henüz kaydedilmemiş not')
      expect(await page.evaluate(() => window.__orPageEl === document.querySelector('[data-slot="or-page"]'))).toBe(true)
      await expect(panel.getByText(tx('or.cap.panelMainBusy'))).toHaveCount(0)
      await expect(page.getByText(tx('or.cap.mainBusyHere'))).toHaveCount(0)
      expect(new URL(page.url()).searchParams.get('or_day')).toBeNull()
      expect(await page.evaluate(() => window.__noReload)).toBe('nobet-rutini')
      await note.fill('')
      await page.locator('[data-slot="or-problem-cancel"]').click()
      await expect(page.locator('[data-slot="or-problem-composer"]')).toHaveCount(0)

      // Başka görünümde (hafta) kaydedilmemiş iş varken "Ana pencerede aç" açmaz: iki pencerede de söylenir
      await page.locator('[data-slot="or-view-switch-wrap"]').getByRole('button', { name: tx('or.view.week'), exact: true }).click()
      await expect(page.locator(PAGE)).toHaveAttribute('data-view', 'week')
      await page.locator('[data-slot="or-week"] [data-slot="or-task-problem"]').first().click()
      const weekNote = page.locator('[data-slot="or-week"] [data-slot="or-problem-composer"] [data-slot="or-problem-note"]')
      await weekNote.fill('Haftalık maddede kaydedilmemiş not')
      await panel.locator('[data-slot="or-panel-main"]').click()
      await expect.poll(acks, { timeout: 10_000 }).toEqual(['opened', 'blocked'])
      await expect(panel.getByText(tx('or.cap.panelMainBusy'))).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText(tx('or.cap.mainBusyHere'))).toBeVisible({ timeout: 10_000 })
      await expect(page.locator(PAGE)).toHaveAttribute('data-view', 'week')
      await expect(weekNote).toHaveValue('Haftalık maddede kaydedilmemiş not')
      expect(await page.evaluate(() => window.__noReload)).toBe('nobet-rutini')

      // Not silinince (kaydedilmemiş iş yok) gün uygulama İÇİNDE açılır — sayfa yeniden yüklenmez, bugün adrese çakılmaz
      await weekNote.fill('')
      await page.locator('[data-slot="or-week"] [data-slot="or-problem-cancel"]').click()
      await expect(page.locator('[data-slot="or-week"] [data-slot="or-problem-composer"]')).toHaveCount(0)
      await panel.locator('[data-slot="or-panel-main"]').click()
      await expect.poll(acks, { timeout: 10_000 }).toEqual(['opened', 'blocked', 'opened'])
      await expect(page.locator(PAGE)).toHaveAttribute('data-view', 'today', { timeout: 10_000 })
      expect(new URL(page.url()).searchParams.get('or_day')).toBeNull()
      expect(await page.evaluate(() => window.__noReload)).toBe('nobet-rutini')

      await checkLayout(page, `main after panel ${vp.name}`, PROBLEMS)
      await finish(page, st, `or-panel-main-${vp.name}`)
    })
  })
}
