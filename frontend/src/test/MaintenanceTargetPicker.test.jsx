import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'
import MaintenanceTargetPicker from '../components/monitoring/MaintenanceTargetPicker.jsx'

/**
 * Bakım hedef seçici (2026-09-17): önce izleme türü, sonra o türün monitörleri.
 * Değer sözleşmesi değişmedi (string[]), "türün tamamı" tek tıkla seçilir/kaldırılır.
 * Çizim shadcn: türler Tabs (role="tab" — Radix tetiği mousedown ile değişir), satırlar Toggle
 * (aria-pressed), çipler Badge.
 */
const OPTIONS = [
  { value: 'a.example.com', type: 'http', name: 'A' },
  { value: 'b.example.com', type: 'http', name: 'B' },
  { value: '10.0.0.1:443', type: 'port', name: 'Port A' },
  { value: 'dns.example.com', type: 'dns', name: 'DNS A' },
]
const typeLabel = (ty) => ({ http: 'HTTP', port: 'Port', dns: 'DNS' }[ty] || ty)
const setup = (value = [], onChange = vi.fn()) => {
  render(<MaintenanceTargetPicker options={OPTIONS} value={value} onChange={onChange} typeLabel={typeLabel} />)
  return onChange
}
const typeTabs = () => screen.getAllByRole('tab')
const tabText = (b) => b.textContent.replace(/\s+/g, ' ').trim()
const itemNames = () => [...document.querySelectorAll('[data-slot="mtp-item-name"]')].map((x) => x.textContent)
const pickType = (re) => fireEvent.mouseDown(typeTabs().find((b) => re.test(b.textContent)), { button: 0 })

describe('MaintenanceTargetPicker', () => {
  it('türler sayılarıyla listelenir; ilk tür seçili gelir ve YALNIZ onun monitörleri çizilir', () => {
    setup()
    expect(typeTabs().map(tabText)).toEqual(['DNS1', 'HTTP2', 'Port1'])   // alfabetik
    expect(typeTabs().find((b) => b.getAttribute('aria-selected') === 'true').textContent).toMatch(/DNS/)
    expect(itemNames()).toEqual(['DNS A'])
  })

  it('tür değişince liste o türe döner; arama o tür içinde süzer', () => {
    setup()
    pickType(/HTTP/)
    expect(itemNames()).toEqual(['A', 'B'])
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'b' } })
    expect(itemNames()).toEqual(['B'])
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'yok' } })
    expect(screen.getByText(/Bu türde eşleşen monitör yok|No monitor in this type matches/)).toBeInTheDocument()
  })

  it('satır bir Toggle: basınca değer eklenir, seçili satır aria-pressed', () => {
    const onChange = setup(['dns.example.com'])
    const row = document.querySelector('[data-slot="mtp-item"]')
    expect(row).toHaveAttribute('aria-pressed', 'true')
    fireEvent.click(row)
    expect(onChange).toHaveBeenCalledWith([])
  })

  it('"türün tamamını seç" o türün HEPSİNİ ekler, ikinci tık kaldırır; diğer türün seçimi korunur', () => {
    const onChange = vi.fn()
    const { rerender } = render(
      <MaintenanceTargetPicker options={OPTIONS} value={['dns.example.com']} onChange={onChange} typeLabel={typeLabel} />)
    pickType(/HTTP/)
    fireEvent.click(screen.getByRole('button', { name: /HTTP türünün tamamını seç|Select every HTTP monitor/ }))
    expect(onChange).toHaveBeenCalledWith(['dns.example.com', 'a.example.com', 'b.example.com'])

    rerender(<MaintenanceTargetPicker options={OPTIONS} value={['dns.example.com', 'a.example.com', 'b.example.com']}
      onChange={onChange} typeLabel={typeLabel} />)
    pickType(/HTTP/)
    fireEvent.click(screen.getByRole('button', { name: /HTTP türünün seçimini kaldır|Clear the HTTP selection/ }))
    expect(onChange).toHaveBeenLastCalledWith(['dns.example.com'])   // DNS seçimi korunur
  })

  it('seçili çipler türüyle listelenir, çipten kaldırılır; sayaç türde "seçili/toplam" gösterir', () => {
    const onChange = setup(['a.example.com', 'dns.example.com'])
    expect(document.querySelector('[data-slot="mtp-selected-count"]').textContent).toMatch(/2/)
    const chips = [...document.querySelectorAll('[data-slot="mtp-chip"]')].map((c) => c.textContent.replace(/\s+/g, ' ').trim())
    expect(chips.some((c) => /HTTP A/.test(c))).toBe(true)
    expect(typeTabs().map(tabText)).toEqual(['DNS1/1', 'HTTP1/2', 'Port1'])
    // Çip kaldırma düğmesinin adı ÇİPİ ayırır (mtp.remove)
    fireEvent.click(screen.getByRole('button', { name: /^(Remove A|A seçimini kaldır)$/ }))
    expect(onChange).toHaveBeenCalled()
    expect(onChange.mock.calls[0][0]).toHaveLength(1)
  })

  it('monitör yoksa açıklayıcı metin, seçim yoksa yönlendirme metni çıkar', () => {
    const { rerender } = render(<MaintenanceTargetPicker options={[]} value={[]} onChange={() => {}} typeLabel={typeLabel} />)
    expect(screen.getByText(/Seçilebilecek monitör bulunamadı|No monitors available to pick/)).toBeInTheDocument()
    rerender(<MaintenanceTargetPicker options={OPTIONS} value={[]} onChange={() => {}} typeLabel={typeLabel} />)
    expect(screen.getByText(/Henüz monitör seçilmedi|No monitors picked yet/)).toBeInTheDocument()
  })

  // Bakım Pencereleri hata avı (2026-12-25): listede olmayan seçili hedef (izleme silindi / yeniden adlandırıldı, eski kayıt)
  // görünmüyor ve sayılmıyordu ama kayıtta gidiyordu — takım yöneticisi sunucunun reddettiği sahipsiz anahtarı kaldıramıyordu.
  it('listede olmayan seçili hedef "listede yok" çipiyle görünür, sayılır ve kaldırılabilir', () => {
    const onChange = setup(['a.example.com', 'http:https://gone.example.com/health', '?:https://legacy.example.com'])
    expect(document.querySelector('[data-slot="mtp-selected-count"]').textContent).toMatch(/3/)
    const unlisted = [...document.querySelectorAll('[data-slot="mtp-chip"][data-unlisted="true"]')]
      .map((c) => c.textContent.replace(/\s+/g, ' ').trim())
    expect(unlisted).toHaveLength(2)
    expect(unlisted[0]).toMatch(/^HTTP https:\/\/gone\.example\.com\/health \((listede yok|not in the list)/)
    expect(unlisted[1]).toMatch(/^https:\/\/legacy\.example\.com \(/)   // tür bilinmiyor: tür etiketi yok
    fireEvent.click(screen.getByRole('button', { name: /^(Remove https:\/\/gone\.example\.com\/health|https:\/\/gone\.example\.com\/health seçimini kaldır)$/ }))
    expect(onChange.mock.calls[0][0]).toEqual(['a.example.com', '?:https://legacy.example.com'])
  })

  it('seçenek listesi boşken de seçili hedefler çip olarak görünür (liste okunamadı ≠ seçim yok)', () => {
    const onChange = vi.fn()
    render(<MaintenanceTargetPicker options={[]} value={['port:db.example.com:5432']} onChange={onChange} typeLabel={typeLabel} />)
    expect(screen.getByText(/Seçilebilecek monitör bulunamadı|No monitors available to pick/)).toBeInTheDocument()
    expect(document.querySelector('[data-slot="mtp-selected-count"]').textContent).toMatch(/1/)
    const chip = document.querySelector('[data-slot="mtp-chip"][data-unlisted="true"]')
    expect(chip.textContent.replace(/\s+/g, ' ')).toMatch(/Port db\.example\.com:5432/)
    // liste yükleniyor / okunamadı olabilir: "silinmiş olabilir" denmez
    expect(chip.textContent).not.toMatch(/listede yok|not in the list/)
    fireEvent.click(chip.querySelector('button'))
    expect(onChange).toHaveBeenCalledWith([])
  })

  it('uzun ad çipte kesilmez: rozet sarar (overflow-visible, whitespace-normal)', () => {
    const long = 'Ödeme altyapısı kurumsal ve bireysel bankacılık uçları sağlık denetimi (Dijital Kanallar / Ödeme Sistemleri)'
    render(<MaintenanceTargetPicker options={[{ value: 'http:x', type: 'http', name: long, target: 'x' }]} value={['http:x']}
      onChange={() => {}} typeLabel={typeLabel} />)
    const chip = document.querySelector('[data-slot="mtp-chip"]')
    expect(chip.textContent).toContain(long)
    expect(chip.className).toMatch(/overflow-visible/)
    expect(chip.className).toMatch(/whitespace-normal/)
  })
})
