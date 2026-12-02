import { describe, it, expect } from 'vitest'
import { render } from './test-utils.jsx'
import DayProgress from '../components/oncallroutine/DayProgress.jsx'

/**
 * Nöbet Rutinleri — günün ilerleme kartı (DayProgress). 2026-12-02 ekran görüntüsü: halka, ortadaki "3/14 · %21" etiketi
 * ve "3 / 14 tamamlandı" metni üst üste biniyordu. Kök neden: App.css `.wr-gauge` halkanın SVG'sini `position: absolute`
 * yapar; halka kutusu boyutsuz olunca 0 × 0 kalıyordu. Kutu halkanın boyutunu (76 px) taşımalı — gerçek yerleşim
 * `e2e/oncall-routines-rail.spec.js` ile ölçülür, burada kutunun boyutu ve etiketin içeriği pinlenir.
 */
const sheet = { workday: true, day: { status: 'OPEN' } }
const progress = { required: 14, done: 3, skipped: 0, overdue: 6, problems_open: 0 }

describe('DayProgress — halka kutusu', () => {
  it('halka kutusu SVG ile aynı sabit boyutu taşır (boyutsuz kutu 0 × 0 kalıp etiketi köşeye kaydırır)', () => {
    const { container } = render(<DayProgress sheet={sheet} progress={progress} />)
    const box = container.querySelector('[data-slot="or-progress-gauge"]')
    expect(box).toBeTruthy()
    expect(box.style.width).toBe('76px')
    expect(box.style.height).toBe('76px')
    const svg = box.querySelector('svg')
    expect(svg.getAttribute('width')).toBe('76')
    expect(svg.getAttribute('height')).toBe('76')
    // Ortadaki etiket kutunun içinde, kutuyu dolduran katmanda
    const overlay = box.querySelector('span[aria-hidden="true"]')
    expect(overlay.className).toContain('inset-0')
    expect(overlay.textContent).toContain('3/14')
  })

  it('zorunlu sayısı bilinmiyorsa etiket "—", halka yine sabit boyutlu', () => {
    const { container } = render(<DayProgress sheet={sheet} progress={{ required: null }} />)
    const box = container.querySelector('[data-slot="or-progress-gauge"]')
    expect(box.style.width).toBe('76px')
    expect(box.querySelector('span[aria-hidden="true"]').textContent).toContain('—')
  })
})
