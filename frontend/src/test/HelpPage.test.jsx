import { describe, it, expect, beforeEach, vi } from 'vitest'
import { render, screen, within, act } from './test-utils.jsx'
import userEvent from '@testing-library/user-event'
import { useLanguage } from '../i18n/index.jsx'
import HelpPage from '../components/HelpPage.jsx'

/**
 * Kılavuz sayfası iki dilli: içerik, İçindekiler ve PDF bağlantısı uygulamanın diline bağlı.
 * Gerçek 100 KB'lık kılavuzları render etmek testi 15 sn timeout'a yaklaştırdığı için
 * her iki ?raw import'u küçük sahte markdown ile değiştiriliyor.
 */
vi.mock('../assets/whitepaper.md?raw', () => ({
  default: '# Kılavuz TR\n\n## Bakım Pencereleri\n\nTürkçe gövde.\n',
}))
vi.mock('../assets/whitepaper.en.md?raw', () => ({
  default: '# Guide EN\n\n## Maintenance Windows\n\nEnglish body.\n',
}))

function LangToggle() {
  const { toggle } = useLanguage()
  return <button onClick={toggle}>dili-degistir</button>
}

function toc() {
  return screen.getByRole('navigation')
}

function downloadLink() {
  // shadcn Button asChild → <a>: legacy sınıf yok, bağlantı rol + erişilebilir adla bulunur (TR/EN)
  return screen.queryByRole('link', { name: /PDF İndir|Download PDF/i })
}

beforeEach(() => {
  localStorage.setItem('site-monitor-lang', 'tr')
  // jsdom scrollBy'ı implemente etmez; TOC tıklaması buna dayanıyor.
  Element.prototype.scrollBy = vi.fn()
})

describe('HelpPage — görünüm (2026-09-11)', () => {
  it('?view=releases ile açılınca Yenilikler paneli, kılavuz TOC değil', async () => {
    window.history.replaceState({}, '', '/?tab=help&view=releases')
    render(<HelpPage />)
    expect(document.querySelector('[data-slot="release-notes"]')).not.toBeNull()
    expect(screen.queryByRole('navigation')).toBeNull()
    window.history.replaceState({}, '', '/')
  })

  it('varsayılan görünüm kılavuz; segment ile Yenilikler\'e geçilir', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)
    expect(screen.getByRole('navigation')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: /Yenilikler/ }))
    expect(document.querySelector('[data-slot="release-notes"]')).not.toBeNull()
  })
})

describe('HelpPage — aynı sekmede param olayı (2026-09-11)', () => {
  it("'sm:tab-params' {view:'releases'} gelince görünüm Yenilikler'e geçer (mount tekrar olmadan)", async () => {
    render(<HelpPage />)
    expect(screen.getByRole('navigation')).toBeInTheDocument()
    await act(async () => { window.dispatchEvent(new CustomEvent('sm:tab-params', { detail: { view: 'releases' } })) })
    expect(document.querySelector('[data-slot="release-notes"]')).not.toBeNull()
  })
})

describe('HelpPage — dil seçimi', () => {
  it('Türkçe arayüzde Türkçe kılavuzu ve TOC girdilerini gösterir', () => {
    render(<HelpPage />)
    expect(within(toc()).getByText('Kılavuz TR')).toBeInTheDocument()
    expect(within(toc()).getByText('Bakım Pencereleri')).toBeInTheDocument()
    expect(within(toc()).queryByText('Guide EN')).not.toBeInTheDocument()
  })

  it('başlıklara paylaşılan slugify ile Türkçe-güvenli id verir', () => {
    render(<HelpPage />)
    // "Bakım Pencereleri" → ı ve harf indirgemesi; PDF çapaları da bu slug'ı kullanır.
    // D3 (2026-12-03, öneri 14): markdown başlıkları bir seviye aşağı (sayfanın tek h1'i sayfa başlığı)
    expect(document.querySelector('h3#bakim-pencereleri')).toBeInTheDocument()
    expect(document.querySelector('h2#kilavuz-tr')).toBeInTheDocument()
    const h1s = document.querySelectorAll('h1')
    expect(h1s.length).toBe(1)
    expect(h1s[0]).toHaveAttribute('data-slot', 'page-title')
  })

  it('İngilizce arayüzde İngilizce kılavuza geçer', () => {
    localStorage.setItem('site-monitor-lang', 'en')
    render(<HelpPage />)
    expect(within(toc()).getByText('Guide EN')).toBeInTheDocument()
    expect(within(toc()).queryByText('Kılavuz TR')).not.toBeInTheDocument()
  })

  it('dil değişince İÇİNDEKİLER de yenilenir', async () => {
    // Regresyon: tocItems modül yükleme anında bir kez hesaplanıyordu — dil değişince
    // içerik değişip TOC eski dilde kalıyordu (EN'de ilk render'dan itibaren yanlış).
    const user = userEvent.setup()
    render(<><LangToggle /><HelpPage /></>)
    expect(within(toc()).getByText('Bakım Pencereleri')).toBeInTheDocument()

    await user.click(screen.getByText('dili-degistir'))

    expect(within(toc()).getByText('Maintenance Windows')).toBeInTheDocument()
    expect(within(toc()).queryByText('Bakım Pencereleri')).not.toBeInTheDocument()
  })
})

describe('HelpPage — PDF bağlantısı', () => {
  it('Türkçede Türkçe PDF ve Türkçe dosya adı verir', () => {
    render(<HelpPage />)
    expect(downloadLink()).toHaveAttribute('href', '/whitepaper.tr.pdf')
    expect(downloadLink()).toHaveAttribute('download', 'Site-Monitor-Kullanim-Kilavuzu.pdf')
  })

  it('İngilizcede İngilizce PDF ve İngilizce dosya adı verir', () => {
    localStorage.setItem('site-monitor-lang', 'en')
    render(<HelpPage />)
    expect(downloadLink()).toHaveAttribute('href', '/whitepaper.en.pdf')
    expect(downloadLink()).toHaveAttribute('download', 'Site-Monitor-User-Guide.pdf')
  })

  it('dil değişince bağlantı da değişir', async () => {
    const user = userEvent.setup()
    render(<><LangToggle /><HelpPage /></>)
    expect(downloadLink()).toHaveAttribute('href', '/whitepaper.tr.pdf')

    await user.click(screen.getByText('dili-degistir'))

    expect(downloadLink()).toHaveAttribute('href', '/whitepaper.en.pdf')
  })
})

describe('HelpPage — gezinme', () => {
  it('TOC tıklaması sayfayı yeniden yüklemez, kabı kaydırır', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)

    await user.click(within(toc()).getByText('Bakım Pencereleri'))

    expect(Element.prototype.scrollBy).toHaveBeenCalled()
    // preventDefault çalıştı → jsdom "navigation not implemented" hatası basmadı
    expect(window.location.hash).toBe('')
  })

  it('başlıkta sürüm rozeti ve dil notu görünür', () => {
    render(<HelpPage />)
    expect(screen.getByText(/^v\d+\.\d+\.\d+/)).toBeInTheDocument()
    expect(screen.getByText(/dil seçimini izler/)).toBeInTheDocument()
  })
})

describe('HelpPage — kılavuzda arama ve görünüm (D3, 2026-12-03)', () => {
  const search = () => document.querySelector('[data-slot="help-search"]')

  it('Türkçe katlamayla arar: "bakim" → Bakım Pencereleri; sonuca tıklamak başlığa gider ve odaklar', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)
    expect(search()).toHaveAttribute('data-page-search')
    await user.type(search(), 'BAKIM')
    const results = await screen.findAllByRole('button', { name: /Bakım Pencereleri/ })
    const hit = results.find((b) => b.getAttribute('data-slot') === 'help-search-result')
    expect(hit).toHaveAttribute('data-id', 'bakim-pencereleri')
    expect(document.querySelector('[data-slot="help-search-live"]').textContent).toMatch(/1/)
    await user.click(hit)
    expect(document.activeElement.id).toBe('bakim-pencereleri')
  })

  it('eşleşme yoksa "bulunamadı" + ipucu; Esc temizler', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)
    await user.type(search(), 'olmayanbirsey')
    expect(await screen.findByText(/Eşleşen bölüm yok/, { selector: '[data-slot="help-search-results"] h2' })).toBeInTheDocument()
    expect(document.querySelector('[data-slot="help-search-empty"]')).toBeInTheDocument()
    await user.keyboard('{Escape}')
    expect(search()).toHaveValue('')
    expect(document.querySelector('[data-slot="help-search-results"]')).toBeNull()
  })

  it('"Aramayı temizle" düğmesi kendini kaldırınca odak arama alanına döner (gövdeye düşmez)', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)
    await user.type(search(), 'bakim')
    await user.click(screen.getByRole('button', { name: /Aramayı temizle|Clear search/ }))
    expect(search()).toHaveValue('')
    expect(document.activeElement).toBe(search())
  })

  it('görünüm Kullanıcı: numarasız bölüm düşer, arama "bu görünümde yok" der; Tümü geri getirir', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)
    await user.click(screen.getByRole('button', { name: /^Kullanıcı$/ }))
    expect(within(toc()).queryByText('Bakım Pencereleri')).not.toBeInTheDocument()
    await user.type(search(), 'bakim')
    expect(document.querySelector('[data-slot="help-search-empty"]').textContent).toMatch(/görünüm/i)
    await user.click(screen.getByRole('button', { name: /^Tümü$/ }))
    expect(within(toc()).getByText('Bakım Pencereleri')).toBeInTheDocument()
  })

  it('arama ve görünüm araçları yalnız kılavuz görünümünde', async () => {
    const user = userEvent.setup()
    render(<HelpPage />)
    expect(document.querySelector('[data-slot="help-tools"]')).not.toBeNull()
    await user.click(screen.getByRole('button', { name: /Yenilikler/ }))
    expect(document.querySelector('[data-slot="help-tools"]')).toBeNull()
  })
})
