import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent } from './test-utils.jsx'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import IncidentPartsPicker from '../components/techerror/incidents/IncidentPartsPicker.jsx'
import { DEFAULT_PARTS, DESCRIPTION_PARTS, FACT_PARTS, TEXT_PARTS } from '../components/techerror/incidents/incidentImportModel.js'

// Olay kaydından konu alırken açıklamaya alınacak bölümlerin seçicisi (2026-12-24): metin bölümleri + olay bilgileri, tümünü
// seç / varsayılana dön / temizle, her olay bilgisinin kısa açıklaması. Denetimli bileşen: değer dışarıda tutulur.
function Harness({ initial = DEFAULT_PARTS, onChange = () => {}, disabled = false }) {
  const [value, setValue] = useState(() => new Set(initial))
  return (
    <IncidentPartsPicker value={value} disabled={disabled}
      onChange={(next) => { setValue(next); onChange(next) }} idPrefix="pp" />
  )
}

const box = () => document.querySelector('[data-slot="te-inc-parts"]')
const checked = () => [...box().querySelectorAll('[data-slot="te-inc-part"]')]
  .filter((r) => r.querySelector('button[role="checkbox"]').getAttribute('aria-checked') === 'true')
  .map((r) => r.getAttribute('data-part'))

describe('IncidentPartsPicker', () => {
  beforeEach(() => {
    try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  })

  it('iki grup: metin bölümleri ve olay bilgileri, sunucu sırasında; varsayılan seçili', () => {
    render(<Harness />)
    const text = box().querySelector('[data-slot="te-inc-parts-text"]')
    const facts = box().querySelector('[data-slot="te-inc-parts-facts"]')
    expect([...text.querySelectorAll('[data-slot="te-inc-part"]')].map((r) => r.getAttribute('data-part'))).toEqual([...TEXT_PARTS])
    expect([...facts.querySelectorAll('[data-slot="te-inc-part"]')].map((r) => r.getAttribute('data-part'))).toEqual([...FACT_PARTS])
    expect(checked()).toEqual([...DEFAULT_PARTS])
    // Grup adları ve olay bilgileri açıklaması ekranda
    expect(screen.getByRole('group', { name: 'Metin bölümleri' })).toBeInTheDocument()
    expect(screen.getByRole('group', { name: 'Olay bilgileri' })).toBeInTheDocument()
    expect(facts.textContent).toContain('Seçilenler açıklamanın başına')
  })

  it('teknik hata adedi seçilebilir; açıklaması adedin sayı alanına zaten aktarıldığını söyler', () => {
    const onChange = vi.fn()
    render(<Harness onChange={onChange} />)
    const cb = screen.getByRole('checkbox', { name: 'Teknik hata adedi' })
    expect(cb).toHaveAccessibleDescription(/sayı alanına zaten aktarılır/)
    fireEvent.click(cb)
    expect([...onChange.mock.calls.at(-1)[0]]).toEqual(['rca', 'impact', 'resolution', 'errors'])
    expect(checked()).toEqual(['rca', 'impact', 'resolution', 'errors'])
  })

  it('seçim her zaman kanonik sırada döner (tıklama sırası değil)', () => {
    const onChange = vi.fn()
    render(<Harness initial={[]} onChange={onChange} />)
    fireEvent.click(screen.getByRole('checkbox', { name: 'SLA ve hata bütçesi' }))
    fireEvent.click(screen.getByRole('checkbox', { name: 'Zaman çizelgesi' }))
    fireEvent.click(screen.getByRole('checkbox', { name: 'Kök neden' }))
    expect([...onChange.mock.calls.at(-1)[0]]).toEqual(['rca', 'timeline', 'sla'])
  })

  it('tümünü seç / varsayılana dön / temizle; durumlarına göre kapalı', () => {
    render(<Harness />)
    const all = box().querySelector('[data-slot="te-inc-parts-all"]')
    const def = box().querySelector('[data-slot="te-inc-parts-default"]')
    const clear = box().querySelector('[data-slot="te-inc-parts-clear"]')
    expect(def).toBeDisabled()
    expect(box().querySelector('[data-slot="te-inc-parts-none"]')).toBeNull()

    fireEvent.click(all)
    expect(checked()).toEqual([...DESCRIPTION_PARTS])
    expect(all).toBeDisabled()
    expect(def).not.toBeDisabled()

    fireEvent.click(clear)
    expect(checked()).toEqual([])
    expect(clear).toBeDisabled()
    // Boş seçim: açıklama boş kalır uyarısı
    expect(box().querySelector('[data-slot="te-inc-parts-none"]').textContent).toContain('açıklaması boş kalır')

    fireEvent.click(def)
    expect(checked()).toEqual([...DEFAULT_PARTS])
  })

  it('kapalıyken hiçbir onay kutusu değişmez', () => {
    const onChange = vi.fn()
    render(<Harness onChange={onChange} disabled />)
    const cb = screen.getByRole('checkbox', { name: 'Teknik açıklama' })
    expect(cb).toBeDisabled()
    fireEvent.click(cb)
    expect(onChange).not.toHaveBeenCalled()
  })

  it('İngilizce etiketler', () => {
    localStorage.setItem(LANG_STORAGE_KEY, 'en')
    render(<Harness />)
    expect(screen.getByRole('checkbox', { name: 'Technical error count' })).toBeInTheDocument()
    expect(screen.getByRole('group', { name: 'Incident facts' })).toBeInTheDocument()
  })
})
