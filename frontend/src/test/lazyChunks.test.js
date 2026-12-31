import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * KAPI (2026-10-09, açılış paketi küçültme): ağır ve seyrek kullanılan parçalar İHTİYAÇ ANINDA yüklenir. Kaynak
 * düzeyinde denetlenir (jsdom paket üretmez) — bir statik `import` geri gelirse parça sessizce açılış paketine ya da
 * bir ekranın ön-yükleme grafiğine döner. Ölçüm (vite build): açılış 2818 → 2207 KB ham (850 → 647 KB gzip);
 * sertifika penceresinin ön-yükleme grafiği ~2 MB → ~0,3 MB; izleme sayfaları ~2 MB → ~0,8 MB.
 */
const SRC = path.resolve(__dirname, '..')
const rel = (f) => path.relative(SRC, f).replace(/\\/g, '/')

function walk(dir, acc = []) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    if (e.isDirectory()) { if (e.name !== 'test' && e.name !== 'assets') walk(path.join(dir, e.name), acc) } else if (/\.(jsx?|mjs)$/.test(e.name)) acc.push(path.join(dir, e.name))
  }
  return acc
}
const FILES = walk(SRC).map((f) => ({ rel: rel(f), src: fs.readFileSync(f, 'utf8') }))
const read = (r) => FILES.find((x) => x.rel === r)?.src ?? ''
const staticImports = (src) => [...src.matchAll(/^\s*import\s+(?:[^'"]*?\s+from\s+)?['"]([^'"]+)['"]/gm)].map((m) => m[1])
const dynamicImports = (src) => [...src.matchAll(/import\(\s*['"]([^'"]+)['"]\s*\)/g)].map((m) => m[1])
const hasStatic = (r, re) => staticImports(read(r)).some((s) => re.test(s))
const hasDynamic = (r, re) => dynamicImports(read(r)).some((s) => re.test(s))
/** `a/B` → içe aktarma yolu `…/a/B` (uzantılı ya da uzantısız) / yalnız uzantılı `…/a/B.jsx` (2026-11-06, PF4 O3). */
const escRe = (x) => x.replace(/[.*+?^${}()|[\]\\/]/g, '\\$&')
const staticPathRe = (name) => new RegExp('(^|/)' + escRe(name) + '(\\.jsx)?$')
const dynamicPathRe = (name) => new RegExp('(^|/)' + escRe(name) + '\\.jsx$')

describe('tembel parça kapısı — açılış paketi ve ekran ön-yükleme grafikleri', () => {
  it('Dil sözlükleri (2026-11-06): tr.js ve en.js hiçbir üretim dosyasından statik içe aktarılmaz; yalnız i18n import() ile', () => {
    // Statik bir içe aktarma (ya da i18n/index.jsx'ten statik TR / EN dışa aktarımı) sözlüğü açılış paketine geri sokar:
    // ölçüm (vite build) — açılış 906 KB gzip, Türkçe sözlük tek başına ~570 KB gzip (varsayılan dil İngilizce).
    const dictRe = /(^|\/)i18n\/(tr|en)(\.js)?$|^\.\/(tr|en)(\.js)?$/
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => dictRe.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    // Sözlük dosyalarının kendisi başlık yorumunda kendi import() çağrısını anar — kapsam dışı
    const dictImporters = FILES.filter(({ rel: r }) => !/^i18n\/(tr|en)\.js$/.test(r))
      .filter(({ src }) => dynamicImports(src).some((s) => dictRe.test(s))).map((x) => x.rel)
    expect(dictImporters).toEqual(['i18n/index.jsx'])
    expect(dynamicImports(read('i18n/index.jsx')).filter((s) => dictRe.test(s)).sort()).toEqual(['./en.js', './tr.js'])
    // Dışa aktarım yolu da kapalı: `export { TR }` / `export { EN }` ya da `export * from './tr.js'` yok
    expect(read('i18n/index.jsx')).not.toMatch(/export\s*\{[^}]*\b(TR|EN)\b[^}]*\}|export\s*\*\s*from\s*['"]\.\/(tr|en)/)
  })

  it('Markdown editörü (@uiw/react-md-editor) yalnız mdEditor/ parçalarında; onlar yalnız import() ile yüklenir', () => {
    const users = FILES.filter(({ src }) => [...staticImports(src), ...dynamicImports(src)].some((s) => s.startsWith('@uiw/react-md-editor')))
      .map((x) => x.rel).sort()
    expect(users).toEqual(['components/ui/mdEditor/MdEditorHighlight.jsx', 'components/ui/mdEditor/MdEditorPlain.jsx'])
    // Prism'in TÜM dil paketini (~600 KB) çeken varsayılan giriş kullanılmaz
    expect(read('components/ui/mdEditor/MdEditorPlain.jsx')).toMatch(/from '@uiw\/react-md-editor\/nohighlight'/)
    expect(read('components/ui/mdEditor/MdEditorHighlight.jsx')).toMatch(/from '@uiw\/react-md-editor\/common'/)
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /MdEditor(Plain|Highlight)(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    expect(hasDynamic('components/ui/mdEditor/LazyMdEditor.jsx', /MdEditorPlain\.jsx$/)).toBe(true)
    expect(hasDynamic('components/ui/mdEditor/LazyMdEditor.jsx', /MdEditorHighlight\.jsx$/)).toBe(true)
  })

  it('Yardım çekmecesi: markdown çizici ve kılavuzlar açılış parçasında değil; yalnız etkin dilin kılavuzu import() ile', () => {
    const drawer = 'components/HelpDrawer.jsx'
    expect(hasStatic(drawer, /^react-markdown$|^remark-gfm$|\?raw$/)).toBe(false)
    expect(hasDynamic(drawer, /help\/HelpDrawerBody\.jsx$/)).toBe(true)
    const body = 'components/help/HelpDrawerBody.jsx'
    expect(hasStatic(body, /\?raw$/)).toBe(false)
    expect(dynamicImports(read(body)).filter((s) => s.endsWith('?raw')).sort())
      .toEqual(['../../assets/whitepaper.en.md?raw', '../../assets/whitepaper.md?raw'])
  })

  it('komut paleti kılavuz başlıklarını (2026-12-03, D1) yalnız import() ile okur; palet kılavuzu ve çekmece gövdesini statik çekmez', () => {
    const headings = 'components/help/guideHeadings.js'
    expect(hasStatic(headings, /\?raw$/)).toBe(false)
    expect(dynamicImports(read(headings)).filter((s) => s.endsWith('?raw')).sort())
      .toEqual(['../../assets/whitepaper.en.md?raw', '../../assets/whitepaper.md?raw'])
    const palette = 'components/CommandPalette.jsx'
    expect(hasStatic(palette, /\?raw$|HelpDrawerBody(\.jsx)?$|^react-markdown$/)).toBe(false)
    expect(hasStatic('components/palette/paletteLocal.js', /\?raw$|admin\/AdminSettings|admin\/AdminPanel/)).toBe(false)
  })

  it('Alarm Geçmişi gürültü panelini (grafik kitaplığı) tembel yükler', () => {
    expect(hasStatic('components/admin/AlertHistory.jsx', /AlertNoisePanel(\.jsx)?$/)).toBe(false)
    expect(hasDynamic('components/admin/AlertHistory.jsx', /AlertNoisePanel\.jsx$/)).toBe(true)
  })

  it('Alarm Geçmişi kesinti takvimini (2026-11-19) yalnız Takvim görünümünde tembel yükler; başka yerde statik içe aktarılmaz', () => {
    expect(hasStatic('components/admin/AlertHistory.jsx', /alerts\/OutageCalendar(\.jsx)?$/)).toBe(false)
    expect(hasDynamic('components/admin/AlertHistory.jsx', /alerts\/OutageCalendar\.jsx$/)).toBe(true)
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)OutageCalendar(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
  })

  it('Sertifika penceresi: Alarm geçmişi, tanılama ve envanter sekmesi yalnız kendi sekmesinde/düğmesinde yüklenir', () => {
    const modal = 'components/CertificateModal.jsx'
    expect(hasStatic(modal, /admin\/AlertHistory(\.jsx)?$|admin\/DiagnosticsModal(\.jsx)?$|inventory\/InventoryDetails(\.jsx)?$/)).toBe(false)
    for (const re of [/admin\/AlertHistory$/, /admin\/DiagnosticsModal\.jsx$/, /inventory\/InventoryDetails\.jsx$/]) {
      expect(hasDynamic(modal, re), String(re)).toBe(true)
    }
  })

  it('Nav: komut paleti başlatıcıyla ilk kullanımda; kısayol listesi, sürüm penceresi, bakım uzatma penceresi tembel', () => {
    expect(hasStatic('components/Nav.jsx', /\/CommandPalette(\.jsx)?$/)).toBe(false)
    expect(hasDynamic('components/CommandPaletteLauncher.jsx', /\/CommandPalette\.jsx$/)).toBe(true)
    expect(hasStatic('components/KeyboardShortcuts.jsx', /ModalShell|ShortcutsDialog/)).toBe(false)
    expect(hasStatic('components/VersionChip.jsx', /VersionPopover/)).toBe(false)
    expect(hasStatic('components/maintenance/SystemMaintenanceLayer.jsx', /SysMaintExtendDialog/)).toBe(false)
  })

  it('Kripto envanteri (2026-10-10): görünüm yalnız kendi sekmesinde, dışa aktarım (jsPDF) yalnız istenince yüklenir', () => {
    const page = 'components/admin/WeakAlgorithmPage.jsx'
    expect(hasStatic(page, /cryptoinv\/CryptoInventoryView(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(page, /cryptoinv\/CryptoInventoryView\.jsx$/)).toBe(true)
    const view = 'components/cryptoinv/CryptoInventoryView.jsx'
    expect(hasStatic(view, /cryptoInventoryExport(\.js)?$|^jspdf/)).toBe(false)
    expect(hasDynamic(view, /cryptoInventoryExport\.js$/)).toBe(true)
    // jsPDF yalnız dışa aktarım modülünde ve yalnız import() ile
    const jspdfUsers = FILES.filter(({ rel: r }) => r.startsWith('components/cryptoinv/'))
      .filter(({ src }) => staticImports(src).some((s) => /^jspdf/.test(s))).map((x) => x.rel)
    expect(jspdfUsers).toEqual([])
    expect(hasDynamic('components/cryptoinv/cryptoInventoryExport.js', /^jspdf$/)).toBe(true)
    const exportStaticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /cryptoInventoryExport(\.js)?$/.test(s))).map((x) => x.rel)
    expect(exportStaticUsers).toEqual([])
  })

  it('Kanal raporları → Analiz görünümü (grafikler) yalnız açılınca yüklenir (2026-10-18, R22)', () => {
    const page = 'components/techerror/TechErrorReportsPage.jsx'
    expect(hasStatic(page, /analytics\/TechErrorAnalytics(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(page, /analytics\/TechErrorAnalytics\.jsx$/)).toBe(true)
    // Başka hiçbir dosya görünümü statik içe aktarmaz (saf model içe aktarılabilir — grafik kitaplığı yok)
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /analytics\/TechErrorAnalytics(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    expect(staticImports(read('components/techerror/analytics/analyticsModel.js')).some((s) => /chart|recharts/.test(s))).toBe(false)
  })

  it('Kanal raporları Excel dışa aktarımı (C14, 2026-10-18): Excel yazıcısı yalnız "Excel\'e aktar" basılınca yüklenir', () => {
    const btn = 'components/techerror/ChannelXlsxButton.jsx'
    expect(hasStatic(btn, /channelExport(\.js)?$|xlsxWriter/)).toBe(false)
    expect(hasDynamic(btn, /\/channelExport\.js$/)).toBe(true)
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /\/channelExport(\.js)?$/.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    expect(hasStatic('components/techerror/ChannelView.jsx', /xlsxWriter|channelExport(\.js)?$/)).toBe(false)
  })

  it('Ekrandan görsel alma (2026-10-18): kırpma penceresi yalnız "Ekrandan al" ile, Görsel paneli yalnız panel adresinde yüklenir', () => {
    const slot = 'components/techerror/capture/SlotCapture.jsx'
    expect(hasStatic(slot, /CaptureCropDialog(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(slot, /\/CaptureCropDialog\.jsx$/)).toBe(true)
    expect(FILES.filter(({ src }) => staticImports(src).some((s) => /CaptureCropDialog(\.jsx)?$/.test(s))).map((x) => x.rel)).toEqual([])
    expect(hasStatic('App.jsx', /capture\/ImagesPanelPage(\.jsx)?$/)).toBe(false)
    expect(hasDynamic('App.jsx', /capture\/ImagesPanelPage(\.jsx)?$/)).toBe(true)
    expect(FILES.filter(({ src }) => staticImports(src).some((s) => /ImagesPanelPage(\.jsx)?$/.test(s))).map((x) => x.rel)).toEqual([])
    // App yalnız bağımlılıksız küçük yardımcıları içe aktarır (paylaşım oturumu / kare okuyucu açılış paketine girmez)
    const appCapture = staticImports(read('App.jsx')).filter((s) => s.includes('/capture/'))
    expect(appCapture).toEqual(['./components/techerror/capture/panelWindow.js'])
    expect(staticImports(read('components/techerror/capture/panelWindow.js'))).toEqual([])
  })

  it('Nöbet rutini Görsel paneli (2026-12-03): sayfa yalnız panel adresinde tembel; App yalnız küçük pencere yardımcısını alır', () => {
    const page = /oncallroutine\/RoutineImagesPanelPage(\.jsx)?$/
    expect(hasStatic('App.jsx', page)).toBe(false)
    expect(hasDynamic('App.jsx', page)).toBe(true)
    expect(FILES.filter(({ src }) => staticImports(src).some((s) => /RoutineImagesPanelPage(\.jsx)?$/.test(s))).map((x) => x.rel)).toEqual([])
    // App'in nöbet rutini statik içe aktarımları: yalnız bağımlılıksız küçük yardımcılar (rutin sayfası tembel kalır)
    const appRoutine = staticImports(read('App.jsx')).filter((s) => s.includes('/oncallroutine/')).sort()
    expect(appRoutine).toEqual(['./components/oncallroutine/displayName.js', './components/oncallroutine/routinePanelWindow.js'])
    expect(staticImports(read('components/oncallroutine/displayName.js'))).toEqual([])
    // Yardımcının kendisi yalnız bağımlılıksız panelWindow.js'i alır (paylaşım oturumu / kare okuyucu açılış paketine girmez)
    expect(staticImports(read('components/oncallroutine/routinePanelWindow.js'))).toEqual(['../techerror/capture/panelWindow.js'])
    // Kırpma penceresi nöbet rutininde de yalnız "Ekrandan al" ile (SlotCapture'ın tembel yükleyicisi)
    for (const f of ['components/oncallroutine/ProblemImages.jsx', 'components/oncallroutine/ProblemComposer.jsx',
      'components/oncallroutine/RoutineImagesPanelPage.jsx', 'components/oncallroutine/RoutineImageFill.jsx']) {
      expect(read(f), f).not.toBe('')
      expect(hasStatic(f, /CaptureCropDialog(\.jsx)?$|captureSession(\.js)?$|frameReader(\.js)?$/), f).toBe(false)
    }
  })

  it('Sistem Sağlığı → Metrikler görünümü (grafikler) yalnız açılınca yüklenir (2026-10-13)', () => {
    const page = 'components/admin/SystemHealth.jsx'
    expect(hasStatic(page, /metrics\/MetricsView(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(page, /metrics\/MetricsView\.jsx$/)).toBe(true)
  })

  it('Sayfa bütünlüğü → Kaynak analizi (2026-10-31): sekme, grafik ve dışa aktarım (jsPDF / Excel) yalnız gerektiğinde yüklenir', () => {
    const page = 'components/PageMonitorPage.jsx'
    expect(hasStatic(page, /resourcescan\/ResourceScanTab(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(page, /resourcescan\/ResourceScanTab\.jsx$/)).toBe(true)
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /resourcescan\/ResourceScanTab(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    // grafik (recharts) panoda tembel; dışa aktarım modülü sekmede tembel; jsPDF yalnız dışa aktarım modülünde ve import() ile
    const dash = 'components/page/resourcescan/ResourceScanDashboard.jsx'
    expect(hasStatic(dash, /ResourceScanTrend(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(dash, /\/ResourceScanTrend\.jsx$/)).toBe(true)
    const tab = 'components/page/resourcescan/ResourceScanTab.jsx'
    expect(hasStatic(tab, /resourceScanExport(\.js)?$|xlsxWriter|^jspdf/)).toBe(false)
    expect(hasDynamic(tab, /\/resourceScanExport\.js$/)).toBe(true)
    const exp = 'components/page/resourcescan/resourceScanExport.js'
    expect(hasStatic(exp, /^jspdf/)).toBe(false)
    expect(hasDynamic(exp, /^jspdf$/)).toBe(true)
    expect(staticImports(read('components/page/resourcescan/resourceScanModel.js')).some((s) => /chart|recharts|jspdf|xlsx/.test(s))).toBe(false)
  })

  it('Kaynak analizi → Görsel aracı (2026-11-14): görsel motoru yalnız tek bağdaştırıcıdan import() ile; araç görünümü ve pencereleri tembel', () => {
    // Motor (utils/imageEngine — Web Worker + kodlayıcılar) HİÇBİR dosyadan statik içe aktarılmaz; onu yalnız
    // imagetool/engineClient.js, o da `import()` ile yükler (motorun kendi iç dosyaları kapsam dışı).
    const engineRe = /(^|\/)imageEngine(\/|$)/
    const outside = FILES.filter(({ rel: r }) => !r.startsWith('utils/imageEngine/'))
    expect(outside.filter(({ src }) => staticImports(src).some((s) => engineRe.test(s))).map((x) => x.rel)).toEqual([])
    expect(outside.filter(({ src }) => dynamicImports(src).some((s) => engineRe.test(s))).map((x) => x.rel))
      .toEqual(['components/page/resourcescan/imagetool/engineClient.js'])
    // Araç görünümü sekmede tembel; karşılaştırma ve duyarlı set pencereleri bağlam dosyasında tembel — başka statik kullanıcı yok
    const tab = 'components/page/resourcescan/ResourceScanTab.jsx'
    expect(hasStatic(tab, /imagetool\/ImageToolView(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(tab, /imagetool\/ImageToolView\.jsx$/)).toBe(true)
    const ctx = 'components/page/resourcescan/imagetool/ImageToolContext.jsx'
    expect(hasDynamic(ctx, /\/ImageCompareDialog\.jsx$/)).toBe(true)
    expect(hasDynamic(ctx, /\/ResponsiveSetDialog\.jsx$/)).toBe(true)
    const lazyOnly = /(^|\/)(ImageToolView|ImageCompareDialog|ResponsiveSetDialog)(\.jsx)?$/
    expect(FILES.filter(({ src }) => staticImports(src).some((s) => lazyOnly.test(s))).map((x) => x.rel)).toEqual([])
    // ZIP paketleyici (fflate) görsel aracında da yalnız import() ile; izleme sayfası yalnız içe aktarmasız "süren iş" kaydını alır
    const tool = FILES.filter(({ rel: r }) => r.startsWith('components/page/resourcescan/imagetool/'))
    expect(tool.filter(({ src }) => staticImports(src).some((s) => /^fflate$|xlsxWriter|^jspdf|recharts/.test(s))).map((x) => x.rel)).toEqual([])
    expect(staticImports(read('components/page/resourcescan/imagetool/imageToolBusy.js'))).toEqual([])
    const page = 'components/PageMonitorPage.jsx'
    expect(staticImports(read(page)).filter((s) => /imagetool\//.test(s))).toEqual(['./page/resourcescan/imagetool/imageToolBusy.js'])
  })

  it('Görsel motoru (2026-11-14): kamu arayüzü yalnız küçük modülleri statik alır; ağır çekirdek Worker\'da ya da import(\'./core.js\') ile', () => {
    const E = 'utils/imageEngine/'
    const engineFiles = FILES.filter(({ rel: r }) => r.startsWith(E))
    const base = (s) => s.replace(/^\.\//, '').replace(/\.js$/, '')
    // index.js: yalnız sabitler / seçenek doğrulama / başlık okuma / önizleme çözmesi (statik); çekirdek yalnız import()
    const LIGHT = ['errors', 'options', 'probe', 'platform']
    expect(staticImports(read(`${E}index.js`)).map(base).sort()).toEqual([...LIGHT].sort())
    expect([...new Set(dynamicImports(read(`${E}index.js`)))]).toEqual(['./core.js'])      // yorum satırı da geçer: tekil küme
    expect(read(`${E}index.js`)).toMatch(/new Worker\(new URL\('\.\/engine\.worker\.js', import\.meta\.url\)/)
    // Küçük modüller ağır parçaları (pipeline, kodlayıcılar, nicemleyici, fflate) içe aktarmaz
    for (const f of LIGHT) {
      expect(staticImports(read(`${E}${f}.js`)).map(base).every((s) => LIGHT.includes(s)), f).toBe(true)
    }
    // core.js'i statik olarak YALNIZ Worker alır; Worker dosyasını hiçbir modül içe aktarmaz (yalnız new URL ile kurulur)
    // Motorun iç dosyasını kim alıyor: motor dizininden `./x.js`, dışarıdan `imageEngine/x` (başka dizinlerdeki aynı adlı
    // dosyalar — ör. manualcert/extract/core.js — sayılmaz)
    const importers = (name) => FILES.filter(({ rel: r, src }) => staticImports(src).some((s) =>
      (r.startsWith(E) && new RegExp(`^\\./${name}(\\.js)?$`).test(s)) || new RegExp(`imageEngine/${name}(\\.js)?$`).test(s)))
      .map((x) => x.rel).sort()
    expect(importers('core')).toEqual([`${E}engine.worker.js`])
    expect(importers('engine\\.worker')).toEqual([])
    // pipeline (ve onun aldığı pngWriter → fflate) yalnız çekirdekten; motor dışından hiçbir dosya motorun iç dosyasını almaz
    expect(importers('pipeline')).toEqual([`${E}core.js`])
    // üst veri ayıklayıcı (strip — METADATA_STRIPPED) da çekirdek yolundadır: yalnız pipeline alır, o da pngWriter'ı alır
    expect(importers('strip')).toEqual([`${E}pipeline.js`])
    // piksel yoğunluğu yazıcısı (density — PNG pHYs CRC'si için pngWriter) da çekirdek yolunda: analyze + pipeline alır
    expect(importers('pngWriter')).toEqual([`${E}density.js`, `${E}pipeline.js`, `${E}strip.js`])
    expect(importers('density')).toEqual([`${E}analyze.js`, `${E}pipeline.js`])
    expect(importers('analyze')).toEqual([`${E}pipeline.js`])
    const outsideUsers = FILES.filter(({ rel: r }) => !r.startsWith(E))
      .filter(({ src }) => [...staticImports(src), ...dynamicImports(src)].some((s) => /imageEngine\/(?!index(\.js)?$)/.test(s))).map((x) => x.rel)
    expect(outsideUsers).toEqual([])
    expect(engineFiles.length).toBeGreaterThan(10)
  })

  it('AVIF kodlayıcısı (2026-11-15): WASM paketi YALNIZ ayrı AVIF Worker\'ında; Worker yalnız URL olarak (?worker&url) kurulur', () => {
    const E = 'utils/imageEngine/'
    const all = (src) => [...staticImports(src), ...dynamicImports(src)]
    // @jsquash/avif (≈ 3 MB WASM + yapıştırıcı) üretim kaynağında YALNIZ avif.worker.js'ten alınır
    expect(FILES.filter(({ src }) => all(src).some((s) => /^@jsquash\//.test(s))).map((x) => x.rel)).toEqual([`${E}avif.worker.js`])
    // avif.worker.js'i hiçbir modül kod olarak almaz: yalnız avifClient.js, Vite'ın `?worker&url` biçimiyle (yalnız adres dizgisi)
    const workerUsers = FILES.filter(({ src }) => all(src).some((s) => /(^|\/)avif\.worker(\.js)?(\?|$)/.test(s)))
    expect(workerUsers.map((x) => x.rel)).toEqual([`${E}avifClient.js`])
    expect(all(read(`${E}avifClient.js`)).filter((s) => /avif\.worker/.test(s))).toEqual(['./avif.worker.js?worker&url'])
    // istemciyi yalnız çekirdek alır (Worker paketinin ağır yolu; ana iş parçacığı yedeği AVIF sunmaz)
    expect(FILES.filter(({ rel: r, src }) => all(src).some((s) => (r.startsWith(E) && /^\.\/avifClient(\.js)?$/.test(s)) || /imageEngine\/avifClient/.test(s)))
      .map((x) => x.rel)).toEqual([`${E}core.js`])
    // istemci de AVIF Worker'ı modül Worker'ı olarak, ilk AVIF kodlamasında kurar (statik değil)
    expect(read(`${E}avifClient.js`)).toMatch(/new Worker\(avifWorkerUrl, \{ type: 'module'/)
    // AVIF Worker'ı yalnız yapıştırıcıyı, ayarları ve WASM ADRESİNİ (?url) alır — eval / new Function yok
    expect(staticImports(read(`${E}avif.worker.js`)).sort()).toEqual([
      '@jsquash/avif/codec/enc/avif_enc.js', '@jsquash/avif/codec/enc/avif_enc.wasm?url', '@jsquash/avif/meta.js'])
    expect(read(`${E}avif.worker.js`)).not.toMatch(/\beval\(|new Function\(/)
  })

  it('Aktivite: ayrıntı sayfası, izleme zaman çizelgesi ve Excel yazıcısı yalnız açılınca yüklenir (2026-11-05)', () => {
    const log = 'components/ActivityLog.jsx'
    expect(hasStatic(log, /activity\/detail\/ActivityDetailPage(\.jsx)?$|activity\/timeline\/MonitorTimelineView(\.jsx)?$/)).toBe(false)
    expect(hasDynamic(log, /activity\/detail\/ActivityDetailPage\.jsx$/)).toBe(true)
    expect(hasDynamic(log, /activity\/timeline\/MonitorTimelineView\.jsx$/)).toBe(true)
    const menu = 'components/activity/ActivityExportMenu.jsx'
    expect(hasStatic(menu, /xlsxWriter(\.js)?$/)).toBe(false)
    expect(hasDynamic(menu, /utils\/xlsxWriter\.js$/)).toBe(true)
  })

  it('Olaylar sayfasında sayfa düzeyinde saniyelik saat yok — süre kendi yaprağında (LiveDuration)', () => {
    const page = read('components/IncidentsPage.jsx')
    expect(page).not.toMatch(/setNowMs/)
    expect(page).not.toMatch(/setInterval\(/)
    for (const r of ['components/incidents/IncidentCard.jsx', 'components/incidents/IncidentsTable.jsx']) {
      expect(hasStatic(r, /\/LiveDuration\.jsx$/), r).toBe(true)
      expect(read(r)).not.toMatch(/nowMs/)
    }
  })

  it('Aktivite ayrıntı sayfası (2026-11-05, act): yalnız import() ile; tanılama pencereleri yalnız düğmeye basılınca', () => {
    // Sayfa (grafik + alarm zinciri) hiçbir yerden statik içe aktarılmaz — liste rotası `act=<id>` ile tembel yükler
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /detail\/ActivityDetailPage(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    // Liste (ActivityLog.jsx) sayfayı bağladığında yalnız import() ile
    if (/ActivityDetailPage/.test(read('components/ActivityLog.jsx'))) {
      expect(hasDynamic('components/ActivityLog.jsx', /activity\/detail\/ActivityDetailPage\.jsx$/)).toBe(true)
    }
    const header = 'components/activity/detail/DetailHeader.jsx'
    expect(hasStatic(header, /DiagnoseDialog(\.jsx)?$/)).toBe(false)
    for (const re of [/http\/diagnose\/HttpDiagnoseDialog\.jsx$/, /keyword\/diagnose\/KeywordDiagnoseDialog\.jsx$/,
      /\/page\/diagnose\/PageDiagnoseDialog\.jsx$/, /pagespeed\/diagnose\/PageSpeedDiagnoseDialog\.jsx$/, /\/diagnose\/NetDiagnoseDialog\.jsx$/]) {
      expect(hasDynamic(header, re), String(re)).toBe(true)
    }
  })

  it('Ayarlar bölümleri, Yönetim sekmeleri ve Sistem Sağlığı ağır alt parçaları yalnız açılınca (2026-11-06, PF4 O3)', () => {
    // Ayarlar: 26 bölüm — hiçbiri statik değil, hepsi import() ile; kabuk tembel bölüm kabını (iskelet + hata sınırı) kullanır
    const settings = 'components/admin/AdminSettings.jsx'
    const SECTIONS = ['SmtpSettings', 'LdapSettings', 'GeneralSettings', 'MonitorGroups', 'PlatformSettings', 'SecretTools', 'DatabaseInfo',
      'WeeklyAvailabilitySettings', 'WeeklyReportAccessSettings', 'CertInventoryReportSettings', 'StormSettings', 'LoginAnomalySettings',
      'DomainDiagnostics', 'BrandingSettings', 'RetentionSettings', 'UserPushSettings', 'NocSettings', 'TechErrorReportSettings',
      'SystemMaintenanceSettings', 'LoginMethodsSettings', 'ThemeSettings', 'grafana/GrafanaDashboardSettings', 'k6engine/K6EngineSettings',
      'alarmfeed/AlarmFeedSettings', 'HolidayCalendarSettings', 'OnCallRoutineSettings']
    for (const name of SECTIONS) {
      expect(hasStatic(settings, staticPathRe(name)), name).toBe(false)
      expect(hasDynamic(settings, dynamicPathRe(name)), name).toBe(true)
    }
    expect(hasStatic(settings, /ui\/LazySection\.jsx$/)).toBe(true)
    // Yönetim: sekiz sekme tembel; özet şeridi statik kalır
    const panel = 'components/admin/AdminPanel.jsx'
    for (const name of ['AlertThresholds', 'EscalationContacts', 'NotificationGroups', 'RecipientSimulator', 'TeamManager', 'UserManager',
      'access/TeamAccessManager', 'forwards/AlertForwardManager']) {
      expect(hasStatic(panel, staticPathRe(name)), name).toBe(false)
      expect(hasDynamic(panel, dynamicPathRe(name)), name).toBe(true)
    }
    expect(hasStatic(panel, /ui\/LazySection\.jsx$/)).toBe(true)
    // Sistem Sağlığı: günlük görünümleri, kullanıcı / veritabanı panelleri ve pencereler tembel
    const health = 'components/admin/SystemHealth.jsx'
    for (const name of ['SmtpLogView', 'PushLogView', 'useractivity/UserActivityPanel', 'DbAnalyticsPanel', 'health/WeeklyAvailLogsModal',
      'httpmetrics/HttpExplorerModal', 'ChartModal', 'HeartbeatHistoryModal']) {
      expect(hasStatic(health, staticPathRe(name)), name).toBe(false)
      expect(hasDynamic(health, dynamicPathRe(name)), name).toBe(true)
    }
  })

  it('Eksikler penceresi (2026-11-17, performans): App içindeki kabuk yalnız hafif modülleri alır; denetleyici yalnız import() ile', () => {
    // Kabuk her oturumda açılış paketindedir — eksikler modelleri / kaynak yükleyicisi / toplu düzeltme ve alarm iletimi
    // modelleri ona statik GİRMEMELİ (eskiden ~120 KB kaynak açılış paketindeydi)
    const shell = 'components/gaps/GapsPrompt.jsx'
    const heavy = /(^|\/)(GapsPromptCore|GapsDialog|GapsFix)(\.jsx)?$|(^|\/)(gapsModel|gapsSources|gapsProfile|gapsExtra|gapsLinks|gapsText|gapsExport)(\.js)?$|bulkModel|alertForwardModel/
    expect(staticImports(read(shell)).filter((x) => heavy.test(x))).toEqual([])
    expect(hasDynamic(shell, /(^|\/)GapsPromptCore\.jsx$/)).toBe(true)
    expect(read(shell)).toMatch(/importWithDeadline\(\(\) => import\('\.\/GapsPromptCore\.jsx'\)\)/)
    // Denetleyicinin ağır modülleri yalnız eksikler klasöründen (o da tembel) içe aktarılır
    const outside = FILES.filter(({ rel: r }) => !r.startsWith('components/gaps/'))
      .filter(({ src }) => staticImports(src).some((x) => /(^|\/)gaps\/(GapsPromptCore|GapsDialog|GapsFix|gapsModel|gapsSources|gapsProfile|gapsExtra)/.test(x)))
      .map((x) => x.rel)
    expect(outside).toEqual([])
    const coreUsers = FILES.filter(({ src }) => staticImports(src).some((x) => /(^|\/)GapsPromptCore(\.jsx)?$/.test(x))).map((x) => x.rel)
    expect(coreUsers).toEqual([])
  })

  it('Kanal notları (2026-11-20): görüntüleyici (react-markdown) ve düzenleyici yalnız lazyParts üzerinden, süre sınırlı import() ile', () => {
    const viewRe = /(^|\/)ChannelNoteView(\.jsx)?$/
    const editorRe = /(^|\/)ChannelNoteEditor(\.jsx)?$/
    const mdRe = /^react-markdown$|^remark-gfm$/
    // Notu gösteren / düzenleten her kabuk hafif kalır: görüntüleyiciyi, düzenleyiciyi ve markdown çiziciyi statik ALMAZ
    for (const f of [
      'components/techerror/ChannelView.jsx', 'components/techerror/ReportEditor.jsx', 'components/techerror/capture/ImagesPanelPage.jsx',
      'components/techerror/TechErrorReportsPage.jsx', 'components/techerror/notes/ChannelNotesTab.jsx',
      'components/techerror/notes/ChannelNotesCard.jsx', 'components/techerror/notes/NoteVersionsDialog.jsx',
      'components/techerror/notes/NoteImageList.jsx', 'components/techerror/notes/lazyParts.jsx', 'components/techerror/notes/noteModel.js',
    ]) {
      expect(read(f), f).not.toBe('')
      expect(hasStatic(f, viewRe), f).toBe(false)
      expect(hasStatic(f, editorRe), f).toBe(false)
      expect(hasStatic(f, mdRe), f).toBe(false)
      expect(hasStatic(f, /^@uiw\/react-md-editor/), f).toBe(false)
    }
    // Hiçbir üretim dosyası iki ağır parçayı statik içe aktarmaz; tek yükleyici lazyParts
    const staticUsers = FILES.filter(({ src }) => staticImports(src).some((s) => viewRe.test(s) || editorRe.test(s))).map((x) => x.rel)
    expect(staticUsers).toEqual([])
    const loaders = FILES.filter(({ src }) => dynamicImports(src).some((s) => viewRe.test(s) || editorRe.test(s))).map((x) => x.rel)
    expect(loaders).toEqual(['components/techerror/notes/lazyParts.jsx'])
    // Süre sınırlı yükleme (asılı kalan parça isteği "yükleniyor"da bırakmasın); çıplak `await import(` yok
    const parts = read('components/techerror/notes/lazyParts.jsx')
    expect(parts).toMatch(/importWithDeadline\(\(\) => import\('\.\/ChannelNoteView\.jsx'\)\)/)
    expect(parts).toMatch(/importWithDeadline\(\(\) => import\('\.\/ChannelNoteEditor\.jsx'\)\)/)
    expect(parts).not.toMatch(/await\s+import\(/)
    // Notlar klasöründe markdown çizici YALNIZ görüntüleyicide; düzenleyici önizlemeyi de tembel görüntüleyiciyle çizer
    const mdUsers = FILES.filter(({ rel: r }) => r.startsWith('components/techerror/'))
      .filter(({ src }) => [...staticImports(src), ...dynamicImports(src)].some((s) => mdRe.test(s))).map((x) => x.rel).sort()
    expect(mdUsers).toEqual(['components/techerror/notes/ChannelNoteView.jsx'])
    const editor = 'components/techerror/notes/ChannelNoteEditor.jsx'
    expect(hasStatic(editor, viewRe)).toBe(false)
    expect(hasStatic(editor, /(^|\/)lazyParts(\.jsx)?$/)).toBe(true)
    expect(hasStatic(editor, /mdEditor\/LazyMdEditor(\.jsx)?$/)).toBe(true)
    // Kabuklar notu tembel sarmalayıcılarla çizer
    expect(hasStatic('components/techerror/notes/ChannelNotesTab.jsx', /(^|\/)lazyParts(\.jsx)?$/)).toBe(true)
    expect(hasStatic('components/techerror/notes/ChannelNotesCard.jsx', /(^|\/)lazyParts(\.jsx)?$/)).toBe(true)
    expect(hasStatic('components/techerror/notes/NoteVersionsDialog.jsx', /(^|\/)lazyParts(\.jsx)?$/)).toBe(true)
  })

  it('SQL Playground (2026-11-13): sonuç grafiği (recharts) ve Excel yazıcısı yalnız import() ile', () => {
    const pg = 'components/admin/SqlPlayground.jsx'
    expect(hasStatic(pg, staticPathRe('sql/ResultChart'))).toBe(false)
    expect(hasDynamic(pg, dynamicPathRe('sql/ResultChart'))).toBe(true)
    for (const f of [pg, 'components/admin/sql/ResultsPanel.jsx']) {
      expect(hasStatic(f, /xlsxWriter(\.js)?$/), f).toBe(false)
      expect(hasStatic(f, /sqlExcelExport(\.js)?$/), f).toBe(false)
      expect(hasDynamic(f, /sqlExcelExport\.js$/), f).toBe(true)
    }
    const chartUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)sql\/ResultChart(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(chartUsers).toEqual([])
  })

  it('Kuantum "Nasıl düzeltilir" (2026-12-12, paket F1): rehber içeriği ve kataloglar yalnız import() ile', () => {
    // Sertifika penceresi (SslCheckerPanel → PqcCertSection) ve Kuantum sayfası yalnız küçük kabuğu (PqcFixDialog)
    // içe aktarır; yapılandırma örnekleri + CA kataloğu tembel PqcFixGuide parçasında.
    const guideUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)PqcFixGuide(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(guideUsers).toEqual([])
    expect(hasDynamic('components/pqc/PqcFixDialog.jsx', dynamicPathRe('PqcFixGuide'))).toBe(true)
    const catalogUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)(configExamples|caGuide)(\.js)?$/.test(s)))
      .map((x) => x.rel).sort()
    expect(catalogUsers).toEqual(['components/pqc/PqcFixGuide.jsx'])
  })

  it('Nabız kullanım kılavuzu (2026-12-25): kılavuz penceresi yalnız "Nasıl kullanılır?" düğmesinden import() ile', () => {
    const users = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)HeartbeatUsageGuide(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(users).toEqual([])
    expect(hasDynamic('components/heartbeat/HeartbeatGuideButton.jsx', dynamicPathRe('HeartbeatUsageGuide'))).toBe(true)
  })

  it('Panom anlık görüntüsü (2026-12-25, P-D): PDF / PNG yazıcısı yalnız Panom menüsünden import() ile; jsPDF yalnız onun içinde', () => {
    const exportRe = /(^|\/)mydashSnapshotExport(\.js)?$/
    expect(FILES.filter(({ src }) => staticImports(src).some((s) => exportRe.test(s))).map((x) => x.rel)).toEqual([])
    expect(FILES.filter(({ src }) => dynamicImports(src).some((s) => exportRe.test(s))).map((x) => x.rel)).toEqual(['components/mydash/MyDashPage.jsx'])
    // Saf model sayfaya statik girer ama jsPDF / yazıcıyı çekmez
    const model = read('components/mydash/mydashSnapshotModel.js')
    expect([...staticImports(model), ...dynamicImports(model)].filter((s) => /jspdf|mydashSnapshotExport/.test(s))).toEqual([])
    expect(staticImports(read('components/mydash/mydashSnapshotExport.js')).filter((s) => /^jspdf/.test(s))).toEqual([])
  })

  it('Kanal raporu görsel düzenleyicisi (2026-12-25, C): pencere yalnız "Düzenle" ile import(); çizim modülleri annotate/ dışından statik alınmaz', () => {
    const users = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)ImageAnnotateDialog(\.jsx)?$/.test(s))).map((x) => x.rel)
    expect(users).toEqual([])
    expect(hasDynamic('components/techerror/ReportImages.jsx', dynamicPathRe('annotate/ImageAnnotateDialog'))).toBe(true)
    const outside = FILES.filter(({ rel: r, src }) => !r.startsWith('components/techerror/annotate/')
      && staticImports(src).some((s) => /(^|\/)annotate\/(annotateModel|annotateCanvas|annotateRender)(\.js)?$/.test(s))).map((x) => x.rel)
    expect(outside).toEqual([])
  })

  it('Şablon düzenleyici (2026-12-25, paket D): form önizlemesi ve bölüm alma penceresi yalnız templateEditorLazy üzerinden import() ile', () => {
    for (const name of ['TemplateFormPreview', 'TemplateSectionImport']) {
      const users = FILES.filter(({ src }) => staticImports(src).some((s) => staticPathRe(name).test(s))).map((x) => x.rel)
      expect(users).toEqual([])
      expect(hasDynamic('components/techerror/templateEditorLazy.jsx', dynamicPathRe(name))).toBe(true)
    }
    expect(hasStatic('components/techerror/TemplateEditor.jsx', /templateEditorLazy(\.jsx)?$/)).toBe(true)
  })
  it('Yıl Özeti (2026-12-31): sayfa yalnız App içinden import() ile; PDF / PNG modülü yalnız sayfadan import() ile, jspdf yalnız onun içinde', () => {
    const pageUsers = FILES.filter(({ src }) => staticImports(src).some((s) => staticPathRe('yearreview/YearReviewPage').test(s))).map((x) => x.rel)
    expect(pageUsers).toEqual([])
    expect(hasDynamic('App.jsx', /(^|\/)yearreview\/YearReviewPage(\.jsx)?$/)).toBe(true)
    const exportUsers = FILES.filter(({ src }) => staticImports(src).some((s) => /(^|\/)yearReviewExport(\.js)?$/.test(s))).map((x) => x.rel)
    expect(exportUsers).toEqual([])
    expect(hasDynamic('components/yearreview/YearReviewPage.jsx', /(^|\/)yearReviewExport\.js$/)).toBe(true)
    const jspdfStatic = FILES.filter(({ rel: r }) => r.startsWith('components/yearreview/'))
      .filter(({ src }) => staticImports(src).some((s) => /^jspdf/.test(s))).map((x) => x.rel)
    expect(jspdfStatic).toEqual([])
    expect(hasDynamic('components/yearreview/yearReviewExport.js', /^jspdf$/)).toBe(true)
  })
})
