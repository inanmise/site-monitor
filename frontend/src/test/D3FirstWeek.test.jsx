import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'
import { TourProvider } from '../components/tour/TourProvider.jsx'
import LandingSuggestCard from '../components/dashboard/LandingSuggestCard.jsx'
import CertDashboardEmpty from '../components/dashboard/CertDashboardEmpty.jsx'
import SkipToContent from '../components/SkipToContent.jsx'
import MonitorEmptyState, { openHelpDrawer } from '../components/monitoring/MonitorEmptyState.jsx'
import MonitorCsvMenu, { requestCsvImport } from '../components/monitoring/csv/MonitorCsvMenu.jsx'
import {
  LANDING_SUGGEST_KEY, LANDING_SUGGEST_TABS, availableChoices, monitorTotalOf, shouldCheckMonitors, shouldShowSuggestion,
  suggestionAnswered,
} from '../components/dashboard/landingSuggestModel.js'
import { MAIN_CONTENT_ID } from '../utils/pageFocus.js'

/**
 * İlk hafta (D3 paketi, 2026-12-03, öneri 9): tek seferlik açılış sayfası önerisi (yalnız İKİ gerçek de BİLİNİYORSA —
 * sertifika kesin 0, izleme okunmuş ve > 0), eylemli boş durumlar (izleme sayfaları + Sertifika Panosu) ve "İçeriğe geç".
 */
// İçe aktarım penceresinin yerine hafif taslak: hangi bileşenin (başlık menüsü / boş durum) çizdiğini gösterir
vi.mock('../components/monitoring/csv/MonitorCsvImportDialog.jsx', () => ({
  default: ({ open, type }) => (open ? <div data-slot="csv-dialog-stub" data-type={type}>dlg</div> : null),
}))
vi.mock('../api/client', () => ({
  api: { monitoring: { getOverview: vi.fn() } },
  formatDate: (s) => s ?? '',
}))
import { api } from '../api/client'

const OPTIONS = ['dashboard', 'monitoring', 'mydash', 'alerthistory']
const overview = (total, types = []) => ({ success: true, data: { totals: { total }, types } })
const tourCtx = { role: 'USER', globalAdmin: false, canWrite: false, mustChangePwd: false, tab: 'dashboard', ready: true }
const done = (checklist = {}) => ({ status: 'completed', version: 99, checklist })

function renderCard({ hasCertificates = false, prefs, options = OPTIONS, tourState = done(), onPersist = vi.fn(), strict = false } = {}) {
  const p = prefs ?? { ready: true, landingTab: null, setLandingTab: vi.fn(() => true) }
  const ui = (
    <TourProvider ctx={tourCtx} tourState={tourState} onPersist={onPersist}>
      <LandingSuggestCard hasCertificates={hasCertificates} prefs={p} options={options} />
    </TourProvider>
  )
  const out = render(ui, strict ? { reactStrictMode: true } : undefined)
  return { ...out, prefs: p, onPersist }
}
const card = () => document.querySelector('[data-slot="landing-suggest"]')

beforeEach(() => { vi.clearAllMocks() })

describe('landingSuggestModel', () => {
  const base = { hasCertificates: false, prefsReady: true, landingTab: null, tourState: done(), options: OPTIONS }

  it('yalnız sertifika KESİN 0 iken izleme sayısı sorulur; bilinmeyen (null) ya da var (true) → sorulmaz', () => {
    expect(shouldCheckMonitors(base)).toBe(true)
    expect(shouldCheckMonitors({ ...base, hasCertificates: null })).toBe(false)
    expect(shouldCheckMonitors({ ...base, hasCertificates: true })).toBe(false)
    expect(shouldCheckMonitors({ ...base, hasCertificates: undefined })).toBe(false)
  })

  it('tercihler hazır değilse, açılış sekmesi seçiliyse ya da öneri yanıtlandıysa sorulmaz', () => {
    expect(shouldCheckMonitors({ ...base, prefsReady: false })).toBe(false)
    expect(shouldCheckMonitors({ ...base, landingTab: 'alerthistory' })).toBe(false)
    expect(shouldCheckMonitors({ ...base, tourState: done({ [LANDING_SUGGEST_KEY]: true }) })).toBe(false)
    expect(suggestionAnswered(done({ [LANDING_SUGGEST_KEY]: true }))).toBe(true)
    expect(suggestionAnswered(null)).toBe(false)
  })

  it('önerilecek sekme yoksa sorulmaz; seçenekler sabit sırada ve yalnız açılabilenler', () => {
    expect(LANDING_SUGGEST_TABS).toEqual(['monitoring', 'mydash'])
    expect(availableChoices(['mydash', 'monitoring'])).toEqual(['monitoring', 'mydash'])
    expect(availableChoices(['mydash'])).toEqual(['mydash'])
    expect(availableChoices(null)).toEqual([])
    expect(shouldCheckMonitors({ ...base, options: ['dashboard'] })).toBe(false)
  })

  it('kart yalnız izleme sayısı OKUNMUŞ ve > 0 iken; 0, null ve sayı olmayan → yok', () => {
    expect(shouldShowSuggestion({ ...base, monitorCount: 3 })).toBe(true)
    expect(shouldShowSuggestion({ ...base, monitorCount: 0 })).toBe(false)
    expect(shouldShowSuggestion({ ...base, monitorCount: null })).toBe(false)
    expect(shouldShowSuggestion({ ...base, monitorCount: Number.NaN })).toBe(false)
    expect(shouldShowSuggestion({ ...base, hasCertificates: null, monitorCount: 5 })).toBe(false)
  })

  it('monitorTotalOf: başarısız / bozuk yanıt null; okunamayan türle 0 bilinmiyor (null), > 0 kanıttır', () => {
    expect(monitorTotalOf(null)).toBeNull()
    expect(monitorTotalOf({ success: false })).toBeNull()
    expect(monitorTotalOf({ success: true, data: {} })).toBeNull()
    expect(monitorTotalOf(overview('x'))).toBeNull()
    expect(monitorTotalOf(overview(-1))).toBeNull()
    expect(monitorTotalOf(overview(0))).toBe(0)
    expect(monitorTotalOf(overview(0, [{ type: 'http', unavailable: true }]))).toBeNull()
    expect(monitorTotalOf(overview(4, [{ type: 'http', unavailable: true }]))).toBe(4)
  })
})

describe('LandingSuggestCard', () => {
  it('sertifika 0 + izleme 5 → kart çıkar, iki seçenek (İzleme Panosu önce), kapat ve hayır düğmeleri', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(5))
    renderCard()
    await waitFor(() => expect(card()).toBeInTheDocument())
    expect(api.monitoring.getOverview).toHaveBeenCalledTimes(1)
    const tabs = [...document.querySelectorAll('[data-slot="landing-suggest-choice"]')].map((b) => b.getAttribute('data-tab'))
    expect(tabs).toEqual(['monitoring', 'mydash'])
    expect(document.querySelector('[data-slot="landing-suggest-dismiss"]')).toBeInTheDocument()
    expect(card()).toHaveAttribute('aria-labelledby', 'landing-suggest-title')
  })

  it('sertifika bilinmiyorsa (null) ya da varsa istek bile atılmaz, kart çıkmaz', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(5))
    renderCard({ hasCertificates: null })
    renderCard({ hasCertificates: true })
    await act(async () => { await Promise.resolve() })
    expect(api.monitoring.getOverview).not.toHaveBeenCalled()
    expect(card()).toBeNull()
  })

  it('izleme 0 ya da okunamadı → kart yok (bilinmeyen ≠ göster)', async () => {
    api.monitoring.getOverview.mockResolvedValueOnce(overview(0))
    const a = renderCard()
    await waitFor(() => expect(api.monitoring.getOverview).toHaveBeenCalledTimes(1))
    await act(async () => { await Promise.resolve() })
    expect(card()).toBeNull()
    a.unmount()
    api.monitoring.getOverview.mockRejectedValueOnce(new Error('ağ'))
    renderCard()
    await waitFor(() => expect(api.monitoring.getOverview).toHaveBeenCalledTimes(2))
    await act(async () => { await Promise.resolve() })
    expect(card()).toBeNull()
  })

  it('istemci eşzamanlı atarsa (kurulmamış / bozuk) çökmez, kart çıkmaz', async () => {
    api.monitoring.getOverview.mockImplementation(() => { throw new TypeError('yok') })
    renderCard()
    await act(async () => { await Promise.resolve(); await Promise.resolve() })
    expect(card()).toBeNull()
  })

  it('açılış sekmesi zaten seçili, tercihler hazır değil ya da öneri yanıtlanmış → istek yok', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(5))
    renderCard({ prefs: { ready: true, landingTab: 'alerthistory', setLandingTab: vi.fn() } })
    renderCard({ prefs: { ready: false, landingTab: null, setLandingTab: vi.fn() } })
    renderCard({ tourState: done({ [LANDING_SUGGEST_KEY]: true }) })
    await act(async () => { await Promise.resolve() })
    expect(api.monitoring.getOverview).not.toHaveBeenCalled()
  })

  it('kabul: açılış sekmesi kaydedilir, yanıt kalıcı işaretlenir, sayfa DEĞİŞMEZ; "Şimdi aç" gider', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(2))
    const nav = vi.fn()
    window.addEventListener('sm:navigate', nav)
    const { prefs, onPersist } = renderCard()
    await waitFor(() => expect(card()).toBeInTheDocument())
    fireEvent.click(document.querySelector('[data-slot="landing-suggest-choice"][data-tab="monitoring"]'))
    expect(prefs.setLandingTab).toHaveBeenCalledWith('monitoring')
    expect(onPersist).toHaveBeenCalledWith({ checklist: { [LANDING_SUGGEST_KEY]: true } })
    expect(card()).toBeNull()
    expect(nav).not.toHaveBeenCalled()
    const open = await screen.findByRole('button', { name: /Şimdi aç|Open now/ })
    fireEvent.click(open)
    expect(nav).toHaveBeenCalledTimes(1)
    expect(nav.mock.calls[0][0].detail.tab).toBe('monitoring')
    window.removeEventListener('sm:navigate', nav)
  })

  it('ret ("Hayır, teşekkürler" ya da kapat): yalnız işaret yazılır, açılış sekmesi değişmez', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(2))
    const { prefs, onPersist } = renderCard()
    await waitFor(() => expect(card()).toBeInTheDocument())
    fireEvent.click(document.querySelector('[data-slot="landing-suggest-dismiss"]'))
    expect(onPersist).toHaveBeenCalledWith({ checklist: { [LANDING_SUGGEST_KEY]: true } })
    expect(prefs.setLandingTab).not.toHaveBeenCalled()
    expect(card()).toBeNull()
  })

  it('yanıt düğmesi kartla kalkınca odak sayfa başlığına taşınır (gövdeye düşmez)', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(2))
    render(
      <main id={MAIN_CONTENT_ID}>
        <div className="app-body">
          <h1 data-slot="page-title">Sertifika Panosu</h1>
          <TourProvider ctx={tourCtx} tourState={done()} onPersist={vi.fn()}>
            <LandingSuggestCard hasCertificates={false} prefs={{ ready: true, landingTab: null, setLandingTab: vi.fn(() => true) }} options={OPTIONS} />
          </TourProvider>
        </div>
      </main>,
    )
    await waitFor(() => expect(card()).toBeInTheDocument())
    const dismiss = document.querySelector('[data-slot="landing-suggest-dismiss"]')
    dismiss.focus()
    fireEvent.click(dismiss)
    await waitFor(() => expect(document.activeElement?.getAttribute('data-slot')).toBe('page-title'))
  })

  it('tercih yazılamazsa (setLandingTab false): hata bildirimi, kart kalır, işaret YAZILMAZ', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(2))
    const { onPersist } = renderCard({ prefs: { ready: true, landingTab: null, setLandingTab: vi.fn(() => false) } })
    await waitFor(() => expect(card()).toBeInTheDocument())
    fireEvent.click(document.querySelector('[data-slot="landing-suggest-choice"][data-tab="mydash"]'))
    expect(onPersist).not.toHaveBeenCalled()
    expect(card()).toBeInTheDocument()
  })

  it('yalnız Kişisel Panom açılabiliyorsa tek seçenek; StrictMode tek istek atar', async () => {
    api.monitoring.getOverview.mockResolvedValue(overview(1))
    renderCard({ options: ['dashboard', 'mydash'], strict: true })
    await waitFor(() => expect(card()).toBeInTheDocument())
    expect(api.monitoring.getOverview).toHaveBeenCalledTimes(1)
    const tabs = [...document.querySelectorAll('[data-slot="landing-suggest-choice"]')].map((b) => b.getAttribute('data-tab'))
    expect(tabs).toEqual(['mydash'])
  })
})

describe('CertDashboardEmpty', () => {
  it('yazma yetkisiyle dört eylem; Domain Ekle ve dosyadan ekleme geri çağrıları', () => {
    const onAddDomain = vi.fn()
    const onAddFromFile = vi.fn()
    const nav = vi.fn()
    window.addEventListener('sm:navigate', nav)
    render(<CertDashboardEmpty canAdd onAddDomain={onAddDomain} onAddFromFile={onAddFromFile} canOpenMonitoring />)
    fireEvent.click(document.querySelector('[data-slot="dash-empty-add"]'))
    fireEvent.click(document.querySelector('[data-slot="dash-empty-file"]'))
    fireEvent.click(document.querySelector('[data-slot="dash-empty-monitoring"]'))
    expect(onAddDomain).toHaveBeenCalledTimes(1)
    expect(onAddFromFile).toHaveBeenCalledTimes(1)
    expect(nav.mock.calls[0][0].detail.tab).toBe('monitoring')
    window.removeEventListener('sm:navigate', nav)
  })

  it('yazma yetkisi yoksa ekleme düğmeleri yok; izleme panosu açılamıyorsa o düğme de yok; kılavuz herkese', () => {
    const help = vi.fn()
    window.addEventListener('sm:help', help)
    render(<CertDashboardEmpty canAdd={false} onAddDomain={() => {}} onAddFromFile={() => {}} canOpenMonitoring={false} />)
    expect(document.querySelector('[data-slot="dash-empty-add"]')).toBeNull()
    expect(document.querySelector('[data-slot="dash-empty-file"]')).toBeNull()
    expect(document.querySelector('[data-slot="dash-empty-monitoring"]')).toBeNull()
    fireEvent.click(document.querySelector('[data-slot="dash-empty-guide"]'))
    expect(help).toHaveBeenCalledTimes(1)
    window.removeEventListener('sm:help', help)
  })

  it('düğmeler dokunmatikte 40 px (sınıf sözleşmesi)', () => {
    render(<CertDashboardEmpty canAdd onAddDomain={() => {}} onAddFromFile={() => {}} canOpenMonitoring />)
    for (const b of document.querySelectorAll('[data-slot^="dash-empty-"]')) {
      expect(b.className).toContain('pointer-coarse:h-10')
    }
  })
})

describe('MonitorEmptyState', () => {
  it('yazma yetkisiyle ekle + CSV + kılavuz; ekle onNew çağırır; ek eylem en başta', () => {
    const onNew = vi.fn()
    render(<MonitorEmptyState type="http" canWrite onNew={onNew} title="Başlık" description="Açıklama"
      extraActions={<button type="button" data-slot="extra-x">x</button>} />)
    const root = document.querySelector('[data-slot="mon-empty"]')
    expect(root).toHaveAttribute('data-type', 'http')
    const order = [...root.querySelectorAll('button')].map((b) => b.getAttribute('data-slot'))
    expect(order).toEqual(['extra-x', 'mon-empty-add', 'mon-empty-csv', 'mon-empty-guide'])
    fireEvent.click(document.querySelector('[data-slot="mon-empty-add"]'))
    expect(onNew).toHaveBeenCalledTimes(1)
  })

  it('yazma yetkisi yoksa yalnız kılavuz; kılavuz sm:help olayı yayar', () => {
    const help = vi.fn()
    window.addEventListener('sm:help', help)
    render(<MonitorEmptyState type="ping" canWrite={false} onNew={() => {}} title="Başlık" />)
    expect(document.querySelector('[data-slot="mon-empty-add"]')).toBeNull()
    expect(document.querySelector('[data-slot="mon-empty-csv"]')).toBeNull()
    fireEvent.click(document.querySelector('[data-slot="mon-empty-guide"]'))
    expect(help).toHaveBeenCalledTimes(1)
    window.removeEventListener('sm:help', help)
  })

  it('"CSV ile aktar" — başlık menüsü dinliyorsa pencere BAŞLIKTA açılır — boş durum kalkınca da kapanmaz', async () => {
    const view = (withEmpty) => (
      <div>
        <div data-slot="hdr"><MonitorCsvMenu type="http" canImport onImported={() => {}} /></div>
        {withEmpty && <MonitorEmptyState type="http" canWrite onNew={() => {}} title="Başlık" />}
      </div>
    )
    const { rerender } = render(view(true))
    fireEvent.click(document.querySelector('[data-slot="mon-empty-csv"]'))
    const stub = await waitFor(() => {
      const el = document.querySelector('[data-slot="csv-dialog-stub"]')
      expect(el).not.toBeNull()
      return el
    })
    expect(stub.closest('[data-slot="hdr"]')).not.toBeNull()
    expect(document.querySelectorAll('[data-slot="csv-dialog-stub"]')).toHaveLength(1)
    // İlk izleme yazıldı → sayfa boş durumu kaldırır; pencere (sonuç ekranı) açık kalır
    rerender(view(false))
    expect(document.querySelector('[data-slot="mon-empty"]')).toBeNull()
    expect(document.querySelector('[data-slot="csv-dialog-stub"]')).not.toBeNull()
  })

  it('"CSV ile aktar" — dinleyen başlık yoksa (ya da yazma izni / tür uymuyorsa) boş durum pencereyi kendisi açar', async () => {
    expect(requestCsvImport('http')).toBe(false)
    const { unmount } = render(<MonitorCsvMenu type="ping" canImport onImported={() => {}} />)
    expect(requestCsvImport('http')).toBe(false)
    unmount()
    const r2 = render(<MonitorCsvMenu type="http" canImport={false} onImported={() => {}} />)
    expect(requestCsvImport('http')).toBe(false)
    r2.unmount()
    render(<MonitorEmptyState type="http" canWrite onNew={() => {}} title="Başlık" />)
    fireEvent.click(document.querySelector('[data-slot="mon-empty-csv"]'))
    const stub = await waitFor(() => {
      const el = document.querySelector('[data-slot="csv-dialog-stub"]')
      expect(el).not.toBeNull()
      return el
    })
    expect(stub.closest('[data-slot="mon-empty"]')).not.toBeNull()
  })

  it('CSV desteği olmayan türde (uptime) içe aktarma düğmesi yok', () => {
    render(<MonitorEmptyState type="uptime" canWrite onNew={() => {}} title="Başlık" />)
    expect(document.querySelector('[data-slot="mon-empty-csv"]')).toBeNull()
    expect(document.querySelector('[data-slot="mon-empty-add"]')).toBeInTheDocument()
  })

  it('openHelpDrawer bölüm verilince detail.section taşır', () => {
    const help = vi.fn()
    window.addEventListener('sm:help', help)
    openHelpDrawer('14.14')
    openHelpDrawer()
    expect(help.mock.calls[0][0].detail).toEqual({ section: '14.14' })
    expect(help.mock.calls[1][0].detail).toEqual({})
    window.removeEventListener('sm:help', help)
  })
})

describe('SkipToContent', () => {
  let main
  beforeEach(() => {
    main = document.createElement('main')
    main.id = MAIN_CONTENT_ID
    document.body.appendChild(main)
  })
  afterEach(() => { main.remove() })

  it('sayfa gövdesi (.app-body) varsa odak ona gelir — üst çubuk atlanır', () => {
    const bodyEl = document.createElement('div')
    bodyEl.className = 'app-body'
    main.appendChild(bodyEl)
    render(<SkipToContent />)
    fireEvent.click(document.querySelector('[data-slot="skip-to-content"]'))
    expect(document.activeElement).toBe(bodyEl)
  })


  it('ilk odaklanabilir bağlantı; tıklayınca odak <main>e, adres değişmez', () => {
    render(<SkipToContent />)
    const link = document.querySelector('[data-slot="skip-to-content"]')
    expect(link.tagName).toBe('A')
    expect(link.getAttribute('href')).toBe(`#${MAIN_CONTENT_ID}`)
    expect(link.className).toContain('sr-only')
    expect(link.className).toContain('focus:not-sr-only')
    expect(link.className).toContain('focus:min-h-10')
    const before = window.location.href
    fireEvent.click(link)
    expect(document.activeElement).toBe(main)
    expect(window.location.href).toBe(before)
  })
})
