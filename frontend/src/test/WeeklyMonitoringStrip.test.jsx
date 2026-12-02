import { describe, it, expect } from 'vitest'
import { render } from './test-utils.jsx'
import WeeklyMonitoringStrip, { ORDER, TYPE_META, rateBand } from '../components/WeeklyMonitoringStrip.jsx'

const card = (type) => `[data-slot="wr-mon-card"][data-type="${type}"]`

const t = (key, ...a) => {
  const m = {
    'wr.monTitle': 'İzleme Göstergeleri', 'wr.monTypeCert': 'Sertifika', 'wr.monTypeHttp': 'HTTP', 'wr.monTypeDomain': 'Alan Adı',
    'wr.monTypePing': 'Ping', 'wr.monTypePort': 'Port', 'wr.monTypeDns': 'DNS', 'wr.monTypeKeyword': 'Keyword',
    'wr.monTypePageSpeed': 'Sayfa Hızı',
    'wr.monLblActive': 'İzleme', 'wr.monLblChecks': 'Kontrol', 'wr.monLblOpened': 'Açılan',
    'wr.monLblResolved': 'Çözülen', 'wr.monLblOpen': 'Açık',
    'wr.monExtraExpiring': '≤30 gün', 'wr.monExtraResp': 'Ort. Yanıt', 'wr.monExtraClosed': 'Kapalı Port', 'wr.monExtraChanges': 'Değişim',
    'wr.monTop3': 'En Sorunlu 3', 'wr.monAlarmsShort': `${a[0]} alarm`, 'wr.monNoMonitors': 'İzleme yok',
    'wr.monBand.good': 'İyi', 'wr.monBand.amber': 'Dikkat', 'wr.monBand.bad': 'Düşük', 'wr.monBand.na': 'Bilinmiyor',
  }
  return m[key] ?? key
}

// Backend snake_case.
const stats = {
  types: [
    { type: 'cert', active_monitors: 5, total_checks: 100, success_rate: 99.8, alarms_opened: 1, alarms_resolved: 0, alarms_open: 1, success_rate_delta: 0.2, extra: 3, top3: [] },
    { type: 'http', active_monitors: 3, total_checks: 50, success_rate: 96.0, alarms_opened: 4, alarms_resolved: 2, alarms_open: 2, success_rate_delta: -1.5, extra: 180, top3: [{ name: 'a.com', success_rate: 90.0, alarms: 2 }] },
    { type: 'domain', active_monitors: 2, total_checks: 14, success_rate: 98.0, alarms_opened: 0, alarms_resolved: 0, alarms_open: 0, success_rate_delta: null, extra: 1, top3: [] },
    { type: 'port', active_monitors: 0, total_checks: 0, success_rate: null, alarms_opened: 0, alarms_resolved: 0, alarms_open: 0, success_rate_delta: null, extra: 0, top3: [] },
  ],
}

describe('WeeklyMonitoringStrip', () => {
  it('stats null → hiçbir şey render etmez', () => {
    const { container } = render(<WeeklyMonitoringStrip stats={null} t={t} />)
    expect(container.querySelector('[data-slot="wr-mon"]')).toBeNull()
  })

  it('kart grid + oran renk eşikleri (99.8 yeşil / 98 amber / 96 kırmızı) + boş kart + delta + top-3', () => {
    const { container, getByText } = render(<WeeklyMonitoringStrip stats={stats} t={t} />)
    expect(getByText('Sertifika')).toBeTruthy()
    expect(container.querySelector(card('cert')).dataset.band).toBe('good')     // cert 99.8
    expect(container.querySelector(card('domain')).dataset.band).toBe('amber')  // domain 98
    expect(container.querySelector(card('http')).dataset.band).toBe('bad')      // http 96
    // P13: bant yalnız renkle değil METİNLE de söylenir
    expect(container.querySelector(card('cert')).querySelector('[data-slot="wr-mon-band"]').textContent).toBe('İyi')
    expect(container.querySelector(card('domain')).querySelector('[data-slot="wr-mon-band"]').textContent).toBe('Dikkat')
    expect(container.querySelector(card('http')).querySelector('[data-slot="wr-mon-band"]').textContent).toBe('Düşük')
    // oranı olmayan kart (port, izleme yok) bant metni göstermez — 'bilinmiyor' yeşil sayılmaz
    expect(container.querySelector(card('port')).querySelector('[data-slot="wr-mon-band"]')).toBeNull()
    expect(getByText('İzleme yok')).toBeTruthy()                          // port aktif 0
    expect(container.querySelector(card('http')).querySelector('[data-slot="wr-mon-delta"]').dataset.dir).toBe('down')  // http kötüleşti
    expect(getByText('a.com')).toBeTruthy()                               // http top-3
  })

  it('metrik satırları: büyük oran + hizalı etiket/değer + türe-özgü ekstra (http ms, cert ≤30 gün)', () => {
    const { getByText, getAllByText } = render(<WeeklyMonitoringStrip stats={stats} t={t} />)
    expect(getByText('99.8')).toBeTruthy()                       // cert erişim oranı (büyük sayı)
    expect(getByText('180 ms')).toBeTruthy()                     // http ort. yanıt ekstrası (birimli)
    expect(getByText('Ort. Yanıt')).toBeTruthy()                 // http ekstra etiketi (yalnız http/ping)
    expect(getAllByText('≤30 gün').length).toBeGreaterThan(0)    // cert + domain ekstra etiketi
    expect(getAllByText('İzleme').length).toBeGreaterThan(0)     // aktif-izleme metrik etiketi (kartlarda tekrar)
    expect(getAllByText('Açık').length).toBeGreaterThan(0)       // açık-alarm metrik etiketi
  })

  it('loading + veri yok → yükleniyor göstergesi', () => {
    const { container } = render(<WeeklyMonitoringStrip stats={null} loading={true} t={t} />)
    expect(container.querySelector('[data-slot="wr-mon"][data-state="loading"]')).toBeTruthy()
  })

  it('SOZLESME: ORDER ile TYPE_META ayni anahtar kumesini tasir', () => {
    // Bu ikisi bir kez ayrik dustu: `pagespeed` ORDER'a eklenmis, TYPE_META'ya eklenmemisti.
    // Sunucu o satiri dondurdugu ilk anda `meta.icon` patlayip HAFTALIK RAPOR SAYFASINI tamamen
    // cokertiyordu (backend o zamana kadar satiri hic uretmedigi icin hata gizli kalmisti).
    // Iki listeyi de elle guncellemek gerekiyor; kapisi burasi.
    expect([...ORDER].sort()).toEqual(Object.keys(TYPE_META).sort())
  })

  it('Sayfa Hizi satiri gelirse karti cizilir (ORDER + TYPE_META birlikte)', () => {
    const { container } = render(<WeeklyMonitoringStrip t={t} stats={{ types: [
      { type: 'pagespeed', active_monitors: 3, total_checks: 40, success_rate: 97.5, extra: 210, top3: [] },
    ] }} />)

    expect(container.querySelectorAll('[data-slot="wr-mon-card"]')).toHaveLength(1)
    expect(container.textContent).toContain('Sayfa Hızı')
    expect(container.textContent).toContain('97.5')
  })

  it('rateBand eşikleri: ≥99.5 iyi, ≥97 dikkat, altı düşük, null bilinmiyor', () => {
    expect(rateBand(99.5)).toBe('good')
    expect(rateBand(99.49)).toBe('amber')
    expect(rateBand(97)).toBe('amber')
    expect(rateBand(96.99)).toBe('bad')
    expect(rateBand(null)).toBe('na')
    expect(rateBand(undefined)).toBe('na')
  })

  it('P13: en sorunlu izleme adı KESİLMEZ (truncate / nowrap yok, title özniteliğine saklanmaz)', () => {
    const long = 'Kurumsal İnternet Şubesi Giriş Sayfası (Bölüm / Dijital Kanallar / Uygulama Geliştirme)'
    const { getByText, container } = render(<WeeklyMonitoringStrip t={t} stats={{ types: [
      { type: 'http', active_monitors: 1, total_checks: 10, success_rate: 90, top3: [{ name: long, success_rate: 90, alarms: 1 }] },
    ] }} />)
    const el = getByText(long)
    expect(el.getAttribute('data-slot')).toBe('wr-mon-top-name')
    expect(el.className).not.toMatch(/truncate|whitespace-nowrap|text-ellipsis/)
    expect(container.querySelector('[title]')).toBeNull()
  })
})
