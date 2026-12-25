import { describe, it, expect, vi, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, act } from './test-utils.jsx'
import { renderHook } from '@testing-library/react'
import { Activity, BarChart3 } from 'lucide-react'
import CollapsibleSection from '../components/ui/CollapsibleSection.jsx'
import MonitorStatsSection from '../components/MonitorStatsSection.jsx'
import { monitorStatsChips, dashboardStatsChips, capChips, toneOfCls, CHIP_TONES } from '../components/ui/sectionSummary.js'
import { useRememberedOpen, readRememberedOpen, writeRememberedOpen, STATS_OPEN_PREFIX } from '../hooks/useRememberedOpen.js'
import { PERSONAL_PREFIXES, clearPersonalStorage } from '../utils/personalStorage.js'

/**
 * İstatistik şeridinin görünürlüğü (2026-12-25, kullanıcı: "Sertifika Panosu sayfasındaki veya diğer sayfalardaki
 * istatistikler alanını daha görünür hale getirelim"): kapalı başlıkta tonlu özet çipleri, sayfa başına hatırlanan
 * aç/kapa seçimi (`sm.stats.open.<sayfa>`, kişisel depo), bilinmeyen değer = çip yok (asla "0").
 */
const t = (k, ...a) => (a.length ? `${k}:${a.join(',')}` : k)
const chips = () => [...document.querySelectorAll('[data-slot="stats-chip"]')]
const bar = () => document.querySelector('[data-slot="stats-toggle"]')

afterEach(() => { window.history.replaceState(null, '', '/') })

describe('sectionSummary — saf kurallar', () => {
  it('toneOfCls: MonitorStatsBar sınıfları tek kaynaktan; bilinmeyen nötr', () => {
    expect(toneOfCls('valid')).toBe('success')
    expect(toneOfCls('warning')).toBe('warning')
    expect(toneOfCls('alert')).toBe('high')
    expect(toneOfCls('critical')).toBe('danger')
    expect(toneOfCls('expired')).toBe('danger')
    expect(toneOfCls('total')).toBe('neutral')
    expect(toneOfCls('nope')).toBe('neutral')
    expect(CHIP_TONES.indexOf('danger')).toBeGreaterThan(CHIP_TONES.indexOf('warning'))
  })

  it('monitorStatsChips: toplam + 0\'dan büyük sorunlar (en ciddi önce), sağlıklı yalnız sorun yokken; bilinmeyen atlanır', () => {
    const items = [
      { key: 'total', label: 'Toplam', value: 12, cls: 'total' },
      { key: 'up', label: 'Sağlıklı', value: 8, cls: 'valid' },
      { key: 'slow', label: 'Yavaş', value: 2, cls: 'warning' },
      { key: 'down', label: 'Arızalı', value: 1, cls: 'critical' },
      { key: 'unacked', label: 'Onaysız', value: 0, cls: 'alert' },
      { key: 'paused', label: 'Duraklatılmış', value: 3, cls: 'paused' },
      { key: 'err', label: 'Hata', value: null, cls: 'error' },
    ]
    expect(monitorStatsChips(items).map((c) => [c.key, c.tone])).toEqual([
      ['total', 'neutral'], ['down', 'danger'], ['slow', 'warning'],
    ])
    const healthy = monitorStatsChips(items.map((i) => (i.cls === 'warning' || i.cls === 'critical' ? { ...i, value: 0 } : i)))
    expect(healthy.map((c) => [c.key, c.tone])).toEqual([['total', 'neutral'], ['up', 'success']])
    // Toplam bilinmiyorsa toplam çipi yok; hiç öğe yoksa boş
    expect(monitorStatsChips([{ key: 'total', label: 'T', value: undefined, cls: 'total' }])).toEqual([])
    expect(monitorStatsChips(null)).toEqual([])
  })

  it('dashboardStatsChips: dört sayı, 0 nötr, stats yoksa BOŞ (asla "0" uydurmaz)', () => {
    expect(dashboardStatsChips(null, t)).toEqual([])
    const list = dashboardStatsChips({ total_certificates: 40, critical_count: 0, warning_count: 3, expired: 2 }, t)
    expect(list.map((c) => [c.key, c.value, c.tone, c.label])).toEqual([
      ['total', 40, 'neutral', 'stat.total'], ['critical', 0, 'neutral', 'stat.critical'],
      ['warning', 3, 'warning', 'stat.warning'], ['expired', 2, 'danger', 'stat.expired'],
    ])
    // Eksik alan çip vermez
    expect(dashboardStatsChips({ total_certificates: 5 }, t).map((c) => c.key)).toEqual(['total'])
  })

  it('capChips: sınırın üstü tek "+N"', () => {
    const list = Array.from({ length: 8 }, (_, i) => ({ key: String(i) }))
    expect(capChips(list, 6)).toEqual({ shown: list.slice(0, 6), rest: 2 })
    expect(capChips(list, 0).rest).toBe(0)
    expect(capChips(undefined, 3)).toEqual({ shown: [], rest: 0 })
  })
})

describe('CollapsibleSection — kapalı başlık özet çipleri', () => {
  const SUMMARY = [
    { key: 'total', label: 'Toplam', value: 9, tone: 'neutral' },
    { key: 'down', label: 'Arızalı', value: 2, tone: 'danger' },
  ]

  function Harness(props) {
    const [open, setOpen] = useState(false)
    return (
      <CollapsibleSection open={open} onOpenChange={setOpen} icon={BarChart3} label="İstatistikler" hint="göster"
        toggleLabel="İstatistikleri göster" {...props}>
        <p>içerik</p>
      </CollapsibleSection>
    )
  }

  it('kapalıyken çipler ipucunun yerine; açıkken çipler kalkar; aria-describedby çip kabına bağlı', () => {
    render(<Harness summary={SUMMARY} />)
    expect(chips().map((c) => c.getAttribute('data-tone'))).toEqual(['neutral', 'danger'])
    expect(chips()[1].textContent).toBe('Arızalı2')
    expect(screen.queryByText('göster')).toBeNull()
    const box = document.querySelector('[data-slot="stats-toggle-summary"]')
    expect(bar().getAttribute('aria-describedby')).toBe(box.id)
    // Çip uzun ad sarar: Badge kesme sınıfı taşımaz
    expect(chips()[0].className).not.toMatch(/truncate|line-clamp/)
    expect(chips()[0].className).toMatch(/whitespace-normal/)
    fireEvent.click(bar())
    expect(chips()).toHaveLength(0)
    expect(bar()).not.toHaveAttribute('aria-describedby')
  })

  it('summary boş / yok → ipucu kalır (bugünkü görünüm)', () => {
    render(<Harness summary={[]} />)
    expect(screen.getByText('göster')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="stats-toggle-summary"]')).toBeNull()
  })

  it('6\'dan fazla çip → ilk 6 + "+N" fazlalık çipi', () => {
    const many = Array.from({ length: 8 }, (_, i) => ({ key: `k${i}`, label: `L${i}`, value: i + 1, tone: 'warning' }))
    render(<Harness summary={many} />)
    expect(chips()).toHaveLength(6)
    expect(document.querySelector('[data-slot="stats-chip-more"]').textContent).toMatch(/2/)
  })

  it('erişilebilir ad yoksa çipler ada karışmaz (ad = başlık), açıklama çipler', () => {
    render(<Harness summary={SUMMARY} toggleLabel={undefined} />)
    expect(bar()).toHaveAccessibleName('İstatistikler')
    expect(bar()).toHaveAccessibleDescription(/Toplam/)
  })
})

describe('useRememberedOpen — sayfa başına hatırlanan seçim', () => {
  it('seçim yokken varsayılan; aç/kapa yazar; resync depodan okur (yazmaz)', () => {
    const { result } = renderHook(() => useRememberedOpen('dashboard', true))
    expect(result.current[0]).toBe(true)
    act(() => result.current[1](false))
    expect(result.current[0]).toBe(false)
    expect(localStorage.getItem('sm.stats.open.dashboard')).toBe('false')
    // Başka kullanıcının kaydı silindi (claimPersonalStorage) → resync varsayılana döner
    localStorage.removeItem('sm.stats.open.dashboard')
    act(() => result.current[2]())
    expect(result.current[0]).toBe(true)
    expect(localStorage.getItem('sm.stats.open.dashboard')).toBeNull()
  })

  it('saklı seçim varsayılanı geçer; bozuk değer / güvensiz sayfa adı = seçim yok', () => {
    localStorage.setItem('sm.stats.open.http', 'true')
    expect(renderHook(() => useRememberedOpen('http', false)).result.current[0]).toBe(true)
    localStorage.setItem('sm.stats.open.dns', 'evet')
    expect(readRememberedOpen('dns')).toBeNull()
    writeRememberedOpen('../x', true)
    expect(readRememberedOpen('../x')).toBeNull()
    expect(localStorage.getItem('sm.stats.open.../x')).toBeNull()
  })

  it('kişisel depo: önek PERSONAL_PREFIXES içinde, çıkışta silinir', () => {
    expect(PERSONAL_PREFIXES).toContain(STATS_OPEN_PREFIX)
    writeRememberedOpen('dashboard', false)
    clearPersonalStorage()
    expect(localStorage.getItem('sm.stats.open.dashboard')).toBeNull()
  })

  it('depolama atarsa sayfa çalışır (okuma = seçim yok, yazma sessiz)', () => {
    const get = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new Error('kapalı') })
    const set = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('kapalı') })
    try {
      const { result } = renderHook(() => useRememberedOpen('dashboard', true))
      expect(result.current[0]).toBe(true)
      act(() => result.current[1](false))
      expect(result.current[0]).toBe(false)
    } finally { get.mockRestore(); set.mockRestore() }
  })
})

describe('MonitorStatsSection — çipler ve hatırlanan seçim', () => {
  const ITEMS = [
    { key: 'total', Icon: Activity, label: 'Toplam', value: 9, cls: 'total' },
    { key: 'down', Icon: Activity, label: 'Kesinti', value: 2, cls: 'critical' },
    { key: 'slow', Icon: Activity, label: 'Yavaş', value: 1, cls: 'warning' },
  ]
  // Sayfaların gerçek deseni: başlangıç = stat süzgeci var mı; aç/kapa = toggle
  function Page({ initialOpen = false, loading = false, total = 9 }) {
    const [open, setOpen] = useState(initialOpen)
    return (
      <MonitorStatsSection loading={loading} total={total} statsVisible={open} onToggle={() => setOpen((v) => !v)}
        items={ITEMS} activeFilter={null} onStatClick={() => {}} onClearFilter={() => {}} shownCount={9} />
    )
  }

  it('kapalı başlık: toplam + sorunlar tonlu çip (en ciddi önce)', () => {
    render(<Page />)
    expect(chips().map((c) => [c.getAttribute('data-key'), c.getAttribute('data-tone')])).toEqual([
      ['total', 'neutral'], ['down', 'danger'], ['slow', 'warning'],
    ])
  })

  it('yükleme sürerken / izleme yokken başlık ve çip yok (bilinmeyen "0" değil)', () => {
    render(<Page loading />)
    expect(bar()).toBeNull()
    expect(chips()).toHaveLength(0)
  })

  it('adreste sekme varken seçim yazılır; yeniden bağlanınca saklı "açık" uygulanır', () => {
    window.history.replaceState(null, '', '/?tab=http')
    const first = render(<Page />)
    expect(bar()).toHaveAttribute('aria-expanded', 'false')
    fireEvent.click(bar())
    expect(bar()).toHaveAttribute('aria-expanded', 'true')
    expect(localStorage.getItem('sm.stats.open.http')).toBe('true')
    first.unmount()
    render(<Page />)
    expect(bar()).toHaveAttribute('aria-expanded', 'true')
    expect(document.querySelectorAll('[data-slot="stat-item"]').length).toBeGreaterThan(0)
  })

  it('saklı "kapalı" + stat= süzgeci → şerit yine AÇIK (sayfanın başlangıcı geçer)', () => {
    window.history.replaceState(null, '', '/?tab=http&stat=down')
    localStorage.setItem('sm.stats.open.http', 'false')
    render(<Page initialOpen />)
    expect(bar()).toHaveAttribute('aria-expanded', 'true')
  })

  it('adreste sekme yokken hiçbir şey yazılmaz (eski davranış)', () => {
    render(<Page />)
    fireEvent.click(bar())
    const keys = Object.keys(localStorage).filter((k) => k.startsWith('sm.stats.open.'))
    expect(keys).toEqual([])
  })

  it('saklı "açık" StrictMode\'da bir kez uygulanır (çift efekt geri kapatmaz)', () => {
    window.history.replaceState(null, '', '/?tab=dns')
    localStorage.setItem('sm.stats.open.dns', 'true')
    render(<Page />, { reactStrictMode: true })
    expect(bar()).toHaveAttribute('aria-expanded', 'true')
  })
})
