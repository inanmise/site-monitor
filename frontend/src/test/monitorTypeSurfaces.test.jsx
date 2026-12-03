import { describe, it, expect } from 'vitest'
import { readFileSync, existsSync, readdirSync } from 'node:fs'
import { resolve } from 'node:path'
import { MONITOR_GUIDES } from '../components/monitorGuides.js'
import { MONITOR_ALERT_TYPES, PAGE_ALERT_TYPES, UPTIME_ALERT_TYPE, UPTIME_PAGE } from '../utils/monitorAlertTypes.js'
import { monitorCheckColumns, CHECK_CONCURRENCY_BY_TYPE } from '../components/check/monitorCheckColumns.jsx'

/**
 * YENİ İZLEME TÜRÜ EKLEYENİ DURDURAN KAPI — arayüz yüzeyleri.
 *
 * <p>Yeni bir izleme türü eklendiğinde checker ve CRUD yazılıyor, sayfa açılıyor, her şey
 * çalışıyor gibi görünüyor; sonra türe özel bir LİSTE atlanıyor. Atlanan liste hata vermiyor,
 * yalnızca o tür oradan yok oluyor. Bu daha önce EN AZ İKİ KEZ oldu ve ikisi de kodda yorumla
 * kayıtlı:
 *
 *   • MaintenanceWindowsPage.MON_TYPES'ta `scripted` yoktu → planlı bakımda sentetik monitörler
 *     susturulamıyordu; tek çare "tüm monitörler" bayrağıyla her şeyi birden susturmaktı.
 *   • ActivityLog.TYPES'ta `SCRIPTED` yoktu → satırlar gri "?" rozetiyle çıkıyor ve tür filtresi
 *     çipi hiç üretilmiyordu.
 *
 * <p>Ayrıca backend tarafında `page` (Sayfa Bütünlüğü) haftalık göstergelerde hiç sayılmıyordu
 * (2026-08-16'da düzeltildi) — arayüz onu bekliyordu ama veri hiç gelmiyordu.
 *
 * <p>Kanonik liste ELLE YAZILMAZ: backend {@code MonitorTypeCatalog.ORDER}'dan ayrıştırılır.
 * Elle yazılsaydı koruma, korumayı kuran kişinin dikkatine bağlı olurdu — tam da kapatmaya
 * çalıştığı hata sınıfı. Backend ikizi: {@code MonitorTypeCatalogTest}.
 */

const FRONTEND_SRC = resolve(__dirname, '..')
const CATALOG = resolve(__dirname,
  '../../../backend/src/main/java/com/sitemonitor/service/MonitorTypeCatalog.java')

function read(relPath) {
  const full = resolve(FRONTEND_SRC, relPath)
  expect(existsSync(full), `beklenen dosya yok: ${relPath}`).toBe(true)
  return readFileSync(full, 'utf8')
}

/**
 * Tür → sayfa dosyası, HARF DUYARSIZ çözülür.
 *
 * <p>Eskiden ad `PascalCase(type) + MonitorPage.jsx` diye ÜRETİLİYORDU. Tek kelimelik türlerde
 * (`page`, `dns`) sorun yok ama `pagespeed` için `PagespeedMonitorPage.jsx` üretiyor, gerçek
 * dosya ise `PageSpeedMonitorPage.jsx`. Bu fark Windows'ta GÖRÜNMEZ (dosya sistemi harf
 * duyarsız, existsSync true döner) ama CI Linux'ta testi kırar — yani kapı geliştiricinin
 * işletim sistemine göre farklı davranıyordu. Artık dizin listelenip küçük harfe indirgenerek
 * eşleştiriliyor: kapının anlamı ("bu türün bir sayfası var mı") korunuyor, ürün adının doğru
 * yazımı (`PageSpeed`) zorlanmadan.
 */
const COMPONENT_FILES = readdirSync(resolve(FRONTEND_SRC, 'components'))
function pageFileFor(type) {
  const wanted = `${type}monitorpage.jsx`
  const hit = COMPONENT_FILES.find(f => f.toLowerCase() === wanted)
  expect(hit, `${type}: components/ altında <Tür>MonitorPage.jsx yok`).toBeTruthy()
  return `components/${hit}`
}

/** Kanonik izleme türleri — backend katalogunun ORDER listesinden. */
function canonicalTypes() {
  const src = readFileSync(CATALOG, 'utf8')
  const at = src.indexOf('ORDER =')
  expect(at, 'MonitorTypeCatalog okundu ama ORDER bulunamadı — yol/regex bozulmuş').toBeGreaterThan(-1)
  const start = src.indexOf('List.of(', at)
  const end = src.indexOf(')', start)
  const types = [...src.slice(start, end).matchAll(/"(\w+)"/g)].map(m => m[1])
  expect(types.length, 'ORDER bulundu ama içinden tür çıkmadı — regex bozulmuş').toBeGreaterThan(0)
  return types
}

const ALL_TYPES = canonicalTypes()
/** Sertifika izlemesinin kendi sayfası/sekmesi yok (Sertifikalar grubundaki "Durum İzleme"). */
const MONITOR_TYPES = ALL_TYPES.filter(t => t !== 'cert')
/**
 * PASİF türler (2026-11-26, Nabız İzleme): SiteMonitor hiçbir yere bağlanmaz, işler sinyal gönderir — "Şimdi kontrol et",
 * toplu kontrol ve kontrol tablosu kolonları YOKTUR. Liste katalogdan değil buradan gelir; aşağıdaki test her girdinin
 * katalogda olduğunu ve sayfasının gerçekten kontrol yüzeyi taşımadığını doğrular (yanlışlıkla muaf tutulan tür kalmaz).
 */
const NO_CHECK_TYPES = ['heartbeat']
const CHECKED_TYPES = MONITOR_TYPES.filter(t => !NO_CHECK_TYPES.includes(t))

/** Kaynaktan bir blok kesip içindeki tırnaklı değerleri toplar; boş çıkarsa test patlar. */
function valuesIn(src, startMarker, endMarker, pattern, label) {
  const from = src.indexOf(startMarker)
  expect(from, `${label}: "${startMarker}" bulunamadı — dosya değişmiş`).toBeGreaterThan(-1)
  const to = src.indexOf(endMarker, from)
  expect(to, `${label}: blok sonu bulunamadı`).toBeGreaterThan(from)
  const found = [...src.slice(from, to).matchAll(pattern)].map(m => m[1])
  expect(found.length, `${label}: blok bulundu ama içinden değer çıkmadı — regex bozulmuş`).toBeGreaterThan(0)
  return found
}

describe('İzleme türü yüzeyleri — yeni tür eklenince hepsi güncellenmeli', () => {
  it('Kanonik liste okunabiliyor ve beklenen türleri içeriyor', () => {
    // Bu iddia listenin BOYUTUNU dondurmuyor; yalnız ayrıştırmanın çalıştığını ve bilinen
    // türlerin orada olduğunu doğruluyor. Yeni tür eklendiğinde bu test DEĞİŞMEDEN geçer,
    // aşağıdakiler ise eksik yüzeyi gösterir.
    expect(ALL_TYPES).toContain('cert')
    expect(ALL_TYPES).toContain('page')
    expect(ALL_TYPES).toContain('scripted')
    expect(MONITOR_TYPES).not.toContain('cert')
  })

  it('Sidebar "İzleme" grubu her izleme türünü içerir', () => {
    // Anasayfadan erişilen ana giriş noktası. Eksik tür = kullanıcı o sayfaya hiç ulaşamaz.
    const ids = valuesIn(read('components/Nav.jsx'),
      "labelKey: 'nav.groupMonitoring'", '],', /id: '([\w-]+)'/g, 'Nav İzleme grubu')
    expect(ids).toEqual(expect.arrayContaining(MONITOR_TYPES))
  })

  it('VALID_TABS her izleme türünü kabul eder (derin bağlantı ?tab=)', () => {
    // Eksik tür: maildeki/paylaşılan bağlantı sessizce dashboard'a düşer.
    // VALID_TABS 2026-10-08'den beri tek kaynakta: utils/appRoutes.js (404 / bilinmeyen sekme paneli de oradan okur).
    const tabs = valuesIn(read('utils/appRoutes.js'),
      'export const VALID_TABS = new Set([', '])', /'([\w-]+)'/g, 'VALID_TABS')
    expect(tabs).toEqual(expect.arrayContaining(MONITOR_TYPES))
  })

  it('Her izleme türünün sayfası var ve iki standart yardım bileşenini kullanıyor', () => {
    // Proje standardı: MonitorHowBox (nasıl/nereden) + MonitorGuideButton (form nasıl doldurulur).
    // Kılavuz düğmesi 2026-09-27'den beri ORTAK başlıkta (monitoring/MonitorPageHeader; telefonda "Diğer" menüsünde):
    // sayfa başlığı TÜRÜYLE çizer → kılavuz o türün rehberini açar. Başlığın kendisi de düğmeyi taşımalı.
    const header = read('components/monitoring/MonitorPageHeader.jsx')
    expect(header, 'MonitorPageHeader: MonitorGuideButton yok').toContain('<MonitorGuideButton')
    for (const type of MONITOR_TYPES) {
      const file = pageFileFor(type)
      const src = read(file)
      expect(src, `${file}: MonitorHowBox yok`).toContain('MonitorHowBox')
      expect(src, `${file}: MonitorPageHeader type="${type}" yok (kılavuz düğmesi)`)
        .toMatch(new RegExp(`<MonitorPageHeader\\b[^>]*\\btype="${type}"`))
    }
  })

  it('monitorGuides her izleme türü için TR+EN rehber taşır', () => {
    for (const type of MONITOR_TYPES) {
      expect(MONITOR_GUIDES, `rehber yok: ${type}`).toHaveProperty(type)
      expect(MONITOR_GUIDES[type].tr, `${type}: TR rehberi boş`).toBeTruthy()
      expect(MONITOR_GUIDES[type].en, `${type}: EN rehberi boş`).toBeTruthy()
    }
  })

  it('Bakım penceresi hedef seçici her türü listeler (sertifika dahil)', () => {
    // Eksik tür: o türün monitörleri planlı bakımda SUSTURULAMAZ. `scripted` burada
    // eksikti ve tek çare "tüm monitörler" bayrağıyla her şeyi birden susturmaktı.
    // 2026-12-03 (İ1): tablo tek kaynağa taşındı — sayfa, izleme kartı ve alarm penceresi aynı listeyi okur.
    const types = valuesIn(read('components/maintenance/maintenanceTargets.js'),
      'export const MON_TYPES = [', '\n]', /\['(\w+)'/g, 'MON_TYPES')
    expect(types).toEqual(expect.arrayContaining(ALL_TYPES))
  })

  it('Etkinlik günlüğü tür rozetleri her türü tanır', () => {
    // Eksik tür: satırlar gri "?" rozetiyle çıkar ve tür filtresi çipi hiç üretilmez.
    // Tür listesi 2026-11-05'ten beri aktivite ekranlarının ortak parçasında (liste, zaman çizelgesi, ilgili satırlar)
    const keys = valuesIn(read('components/activity/ActivityParts.jsx'),
      'export const TYPES = [', '\n]', /key: '(\w+)'/g, 'ActivityParts TYPES')
    const upper = ALL_TYPES.map(t => t.toUpperCase())
    expect(keys).toEqual(expect.arrayContaining(upper))
  })

  it('Giriş sayfasının "İzle" vitrini her izleme türü için bir çip taşır', () => {
    // Bu vitrin ürünün ilk izlenimi. Sayfa Bütünlüğü ve Sentetik (k6) burada YOKTU: ikisi de
    // tam birer izleme türüyken (kendi sayfası, alarmları, haftalık raporu var) giriş
    // ekranında hiç görünmüyorlardı.
    const src = read('pages/Login.jsx')
    const keys = valuesIn(src, "key: 'login.pillarMonitor'", '],', /key: 'login\.(cap\w+)'/g,
      'Login İzle vitrini')
    for (const type of ALL_TYPES) {
      const expected = `cap${type[0].toUpperCase()}${type.slice(1)}`
      expect(keys, `giriş sayfası vitrininde çip yok: ${type} (${expected})`).toContain(expected)
    }
  })

  it('"N izleme türü" metnindeki sayı vitrindeki çip sayısıyla TUTAR (TR ve EN)', () => {
    // Metin "10 izleme türü" derken vitrinde 8 çip vardı. Pazarlama cümlesindeki sayı elle
    // yazıldığı için tür eklendikçe sessizce yanlışa dönüşüyor; artık çiplerle kilitli.
    const chips = valuesIn(read('pages/Login.jsx'), "key: 'login.pillarMonitor'", '],',
      /key: 'login\.(cap\w+)'/g, 'Login İzle vitrini').length

    // İki sözlük ayrı dosyalarda (2026-10-02, öneri 22: EN lazy chunk) — ikisi birlikte taranır.
    const i18n = read('i18n/tr.js') + '\n' + read('i18n/en.js')
    // Kaçışlı tırnağa dikkat: TR metni "uptime\'a" içeriyor ve naif [^']* orada kesiliyor.
    const claims = [...i18n.matchAll(/'login\.pillarMonitorDesc':\s*'((?:[^'\\]|\\.)*)'/g)].map(m => m[1])
    expect(claims.length, 'pillarMonitorDesc iki dilde de bulunmalı').toBe(2)

    for (const claim of claims) {
      const n = /(\d+)/.exec(claim)
      expect(n, `metinde sayı yok: ${claim}`).not.toBeNull()
      expect(Number(n[1]), `metindeki sayı çip sayısıyla tutmuyor: "${claim}"`).toBe(chips)
    }
  })

  // ── Alarm sekmesinin TIP KAPSAMI ────────────────────────────────────────────────────────
  //
  // Izleme modallarindaki "Alarmlar" sekmesi yalniz URL/host'a gore suzuluyordu: ayni hedefi
  // izleyen HER monitorun alarmi oraya dusuyordu (Sayfa Hizi modalinde HTTP'nin SSL alarmi ve
  // Sayfa Butunlugu alarmi gorunuyordu). Artik her sayfa kendi tip kumesini geciyor; o kume
  // backend katalogunun aynasi olmak ZORUNDA, yoksa bir tur eklenince alarmi hicbir sayfada
  // gorunmez ya da yanlis sayfada gorunur.

  /** MonitorTypeCatalog.ALERT_TYPES → { tur: [tip, ...] } */
  function catalogAlertTypes() {
    const src = readFileSync(CATALOG, 'utf8')
    const at = src.indexOf('ALERT_TYPES =')
    expect(at, 'MonitorTypeCatalog okundu ama ALERT_TYPES bulunamadi').toBeGreaterThan(-1)
    // Blok: "ALERT_TYPES = Map.of( ... );" — ilk noktali virgule kadar.
    const block = src.slice(at, src.indexOf(');', at))
    const out = {}
    for (const m of block.matchAll(/"(\w+)",\s*Set\.of\(([^)]*)\)/g)) {
      out[m[1]] = [...m[2].matchAll(/"(\w+)"/g)].map(x => x[1])
    }
    expect(Object.keys(out).length, 'ALERT_TYPES bulundu ama icinden tur cikmadi — regex bozulmus')
      .toBeGreaterThan(5)
    return out
  }

  it('MONITOR_ALERT_TYPES backend katalogunun BIREBIR aynasi', () => {
    const catalog = catalogAlertTypes()
    // Anahtarlar ayni kume olmali: eksik tur = o turun alarmlari sekmede hic gorunmez,
    // fazla tur = katalogda olmayan bir tip sunucuya gonderilir.
    expect(Object.keys(MONITOR_ALERT_TYPES).sort()).toEqual(Object.keys(catalog).sort())
    for (const [type, types] of Object.entries(catalog)) {
      expect([...MONITOR_ALERT_TYPES[type]].sort(), `${type}: alarm tipleri katalogla ayrismis`)
        .toEqual([...types].sort())
    }
  })

  it('PAGE_ALERT_TYPES (sayfa kategorisi, 2026-11-19) backend kuralının aynası: http ACCESSIBILITY\'siz, uptime yalnız ACCESSIBILITY', () => {
    const src = readFileSync(CATALOG, 'utf8')
    const page = /UPTIME_PAGE\s*=\s*"(\w+)"/.exec(src)?.[1]
    const acc = /UPTIME_ALERT_TYPE\s*=\s*"(\w+)"/.exec(src)?.[1]
    expect(page, 'MonitorTypeCatalog.UPTIME_PAGE okunamadı').toBe(UPTIME_PAGE)
    expect(acc, 'MonitorTypeCatalog.UPTIME_ALERT_TYPE okunamadı').toBe(UPTIME_ALERT_TYPE)
    const catalog = catalogAlertTypes()
    expect(Object.keys(PAGE_ALERT_TYPES).sort()).toEqual([...Object.keys(catalog), page].sort())
    for (const [type, types] of Object.entries(catalog)) {
      expect([...PAGE_ALERT_TYPES[type]].sort(), `${type}: sayfa tipleri`).toEqual(types.filter((x) => x !== acc).sort())
    }
    expect(PAGE_ALERT_TYPES[page]).toEqual([acc])
    // her alarm tipi TEK sayfada
    const all = Object.values(PAGE_ALERT_TYPES).flat()
    expect(new Set(all).size).toBe(all.length)
  })

  it('Her izleme sayfası İzlemeler | Alarmlar görünümünü KENDİ sayfa kategorisiyle taşır (2026-11-19)', () => {
    const PAGES = {
      http: 'components/HttpMonitorPage.jsx', ping: 'components/PingMonitorPage.jsx', port: 'components/PortMonitorPage.jsx',
      dns: 'components/DnsMonitorPage.jsx', domain: 'components/DomainMonitorPage.jsx', keyword: 'components/KeywordMonitorPage.jsx',
      page: 'components/PageMonitorPage.jsx', pagespeed: 'components/PageSpeedMonitorPage.jsx',
      scripted: 'components/ScriptedMonitorPage.jsx', dbquery: 'components/DbQueryMonitorPage.jsx',
      heartbeat: 'components/HeartbeatMonitorPage.jsx',
      uptime: 'components/UptimePage.jsx', cert: 'App.jsx',
    }
    for (const [type, file] of Object.entries(PAGES)) {
      const src = read(file)
      expect(src, `${file}: görünüm hook'u yok ya da başka kategori`).toMatch(new RegExp(`useMonitorAlarmsView\\('${type}'`))
      expect(src, `${file}: görünüm anahtarı yok`).toContain('<MonitorViewSwitch view=')
      expect(src, `${file}: gövde sarmalayıcısı yok`).toContain('<MonitorPageBody view=')
    }
    // Her izleme türü (katalog) + Erişilebilirlik + sertifika kapsandı
    expect(Object.keys(PAGES).sort()).toEqual(Object.keys(PAGE_ALERT_TYPES).sort())
  })

  it('Her izleme sayfasi Alarmlar sekmesine KENDI tip kumesini geciyor', () => {
    // Tip gecilmezse sekme yine calisir ama BASKA monitorlerin alarmlarini listeler — sessiz
    // hata: ekran dolu gorunur, sadece yanlis doludur.
    const PAGES = {
      page: 'components/PageMonitorPage.jsx',
      pagespeed: 'components/PageSpeedMonitorPage.jsx',
      http: 'components/HttpMonitorPage.jsx',
      keyword: 'components/KeywordMonitorPage.jsx',
      ping: 'components/PingMonitorPage.jsx',
      port: 'components/PortMonitorPage.jsx',
      domain: 'components/DomainMonitorPage.jsx',
      scripted: 'components/ScriptedMonitorPage.jsx',
      dbquery: 'components/DbQueryMonitorPage.jsx',
      heartbeat: 'components/HeartbeatMonitorPage.jsx',
      dns: 'components/DnsDetailModal.jsx',
    }
    for (const [type, file] of Object.entries(PAGES)) {
      const src = read(file)
      expect(src, `${file}: AlertHistory'ye types gecilmemis`)
        .toContain(`types={alertTypesFor('${type}')}`)
    }
  })

  it('Her izleme sayfası sayfa düzeyi TOPLU kontrol yüzeyini taşır', () => {
    // Eksik sayfa hata VERMEZ; o türde toplu kontrol yalnızca yok olur — MonitorHowBox /
    // MonitorGuideButton kapısıyla aynı hata sınıfı. Depolama anahtarı da tür başına ayrı
    // olmalı: tek anahtar paylaşılırsa bir sayfadaki takım seçimi panonunkini ezer.
    // "Şimdi Kontrol Et (N)" düğmesi ortak başlıkta (MonitorPageHeader `check` prop'u → CheckAllButton, 2026-09-27).
    expect(read('components/monitoring/MonitorPageHeader.jsx'), 'MonitorPageHeader: CheckAllButton yok').toContain('<CheckAllButton')
    for (const type of CHECKED_TYPES) {
      const file = pageFileFor(type)
      const src = read(file)
      expect(src, `${file}: MonitorPageHeader check={…} yok (toplu kontrol düğmesi)`)
        .toMatch(/<MonitorPageHeader\b[\s\S]{0,1200}?\bcheck=\{\{\s*count: checkable\.length/)
      expect(src, `${file}: MonitorCheckRunModal yok`).toContain('MonitorCheckRunModal')
      expect(src, `${file}: useCheckRun yok`).toContain('useCheckRun')
      expect(src, `${file}: takım seçici tür başına anahtar kullanmıyor`)
        .toContain(`sm.checkRun.teams.${type}`)
    }
  })

  it('Her izleme türünün kontrol tablosu kolonu ve eşzamanlılık tavanı var', () => {
    for (const type of CHECKED_TYPES) {
      expect(CHECK_CONCURRENCY_BY_TYPE, `eşzamanlılık tavanı yok: ${type}`).toHaveProperty(type)
      const { targetOf, columns } = monitorCheckColumns(type, (k) => k)
      expect(typeof targetOf, `${type}: targetOf yok`).toBe('function')
      expect(columns.length, `${type}: kolon üretilmedi`).toBeGreaterThan(0)
      // 403/429/ağ hatası satırında gövde YOKTUR; tek bir kolon orada patlarsa tüm koşum
      // tablosu çizilemez ve kullanıcı boş ekrana bakar.
      expect(() => columns.forEach(c => c.render({ monitor: {}, data: null })),
        `${type}: data yokken kolon patlıyor`).not.toThrow()
      expect(() => targetOf(undefined), `${type}: monitör yokken targetOf patlıyor`).not.toThrow()
    }
  })

  it('Pasif türler (NO_CHECK_TYPES) katalogda var ve sayfaları kontrol yüzeyi TAŞIMAZ', () => {
    // Muafiyet yalnız gerçekten pasif türler için: listede kalan ama sayfasına toplu kontrol eklenmiş bir tür,
    // katalogdan çıkmış bir tür ya da yazım hatası burada kırmızıdır.
    for (const type of NO_CHECK_TYPES) {
      expect(MONITOR_TYPES, `katalogda yok: ${type}`).toContain(type)
      const src = read(pageFileFor(type))
      expect(src, `${type}: pasif türün sayfasında toplu kontrol var`).not.toMatch(/<MonitorPageHeader\b[\s\S]{0,1200}?\bcheck=\{/)
      expect(src, `${type}: pasif türün sayfası useCheckRun kullanıyor`).not.toContain('useCheckRun')
      expect(CHECK_CONCURRENCY_BY_TYPE, `${type}: pasif türe eşzamanlılık tavanı verilmiş`).not.toHaveProperty(type)
    }
  })

  it('Haftalık izleme şeridi sırası katalogla BİREBİR aynı', () => {
    // Sıra ayrışırsa aynı rapor iki yerde farklı okunur; eksik tür ise satırı hiç çizilmez.
    const order = valuesIn(read('components/WeeklyMonitoringStrip.jsx'),
      'const ORDER = [', ']', /'(\w+)'/g, 'WeeklyMonitoringStrip ORDER')
    expect(order).toEqual(ALL_TYPES)
  })
})
