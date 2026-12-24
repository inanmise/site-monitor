import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { render, screen, fireEvent, act } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import Field from '../components/ui/Field.jsx'
import CollapsibleSection from '../components/ui/CollapsibleSection.jsx'
import { BarChart3 } from 'lucide-react'

/**
 * Olay kaydı formu — her alanın yanında yardım ikonu (2026-12-24, "Olay geçmişi görünürlük").
 * `ui/Field` isteğe bağlı `help` alır: ikon etiketin YANINDA, etiketin DIŞINDA (kontrolün erişilebilir adı değişmez),
 * erişilebilir adı "Yardım: <alan adı>". Yardımsız alanın DOM'u eskisiyle aynı. Anahtarlar `inc.help.<alan>` dinamik
 * kurulduğundan i18n-used-keys kapısı göremez — burada TR + EN varlıkları denetlenir.
 * Ayrıca paylaşılan CollapsibleSection'ın geriye uyumlu yeni rozeti.
 */
vi.mock('../api/client', () => ({
  api: new Proxy({}, { get: () => new Proxy({}, { get: () => vi.fn(() => Promise.resolve({ success: true, data: [] })) }) }),
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  formatDateOnly: (s) => s ?? '',
}))
vi.mock('../components/ui/MarkdownEditor.jsx', () => ({
  default: ({ value, onChange }) => <textarea data-slot="md-edit" value={value || ''} onChange={(e) => onChange(e.target.value)} />,
}))

import IncidentFormModal from '../components/incidenthistory/IncidentFormModal.jsx'

const FORM_SRC = readFileSync(resolve(__dirname, '../components/incidenthistory/IncidentFormModal.jsx'), 'utf8')
const HELP_KEYS = [...new Set([...FORM_SRC.matchAll(/help="(inc\.help\.[A-Za-z0-9_.]+)"/g)].map((m) => m[1]))]
const tick = () => act(() => new Promise((r) => setTimeout(r, 0)))

beforeEach(() => { localStorage.setItem('site-monitor-lang', 'tr') })
afterEach(() => { localStorage.removeItem('site-monitor-lang') })

describe('olay formu yardım anahtarları', () => {
  it('formdaki her alan bir yardım anahtarı taşır ve TR + EN metni dolu', () => {
    expect(HELP_KEYS.length).toBeGreaterThanOrEqual(30)
    for (const k of HELP_KEYS) {
      expect(TR[k], `TR ${k}`).toBeTruthy()
      expect(EN[k], `EN ${k}`).toBeTruthy()
      expect(TR[k].trim().length, `TR ${k} kısa`).toBeGreaterThanOrEqual(25)
      expect(EN[k].trim().length, `EN ${k} kısa`).toBeGreaterThanOrEqual(25)
    }
  })

  it('form açılınca her alanın yanında "Yardım: <alan>" adlı ikon; alanın kendi adı değişmez', async () => {
    // Kesinti ID yalnız "Kesinti kaynaklı mı?" Evet iken çizilir — tüm alanları görmek için Evet'le açılır
    render(<IncidentFormModal mode="edit" initial={{ id: 9, title: 'Ödeme kesintisi', occurred_at: '2026-11-16T10:00:00', team_id: 1, outage_related: true, outage_id: 'INC-1' }} teams={[{ id: 1, name: 'Takım A' }]} onSubmit={vi.fn()} onClose={() => {}} />)
    const dlg = screen.getByRole('dialog')
    const helps = [...dlg.querySelectorAll('[aria-label^="Yardım: "]')]
    // Bölümler forceMount (gizli olanlar da DOM'da) → her alanın ikonu sayılır
    expect(helps.length).toBe(HELP_KEYS.length)
    expect(helps.every((h) => h.getAttribute('role') === 'button')).toBe(true)
    // İkon hiçbir zaman <label> içinde değil (kontrolün erişilebilir adına "Yardım" eklenmez) ve etiket satırında durur
    for (const h of helps) {
      expect(h.closest('label')).toBeNull()
      expect(h.closest('[data-slot="field-label-row"]')).not.toBeNull()
    }
  })
})

describe('ui/Field help', () => {
  it('yardım verilince etiket satırında ikon; tıklayınca açıklama açılır', async () => {
    render(
      <Field label="Başlık" help="inc.help.title">
        {({ id }) => <input id={id} data-slot="probe" />}
      </Field>,
    )
    expect(document.querySelector('[data-slot="field-label-row"]')).not.toBeNull()
    const btn = screen.getByRole('button', { name: 'Yardım: Başlık' })
    expect(screen.getByLabelText('Başlık')).toBe(document.querySelector('[data-slot="probe"]'))
    await tick()
    fireEvent.click(btn)
    await tick()
    expect(document.body.textContent).toContain(TR['inc.help.title'])
  })

  it('yardım yoksa DOM eskisiyle aynı (satır sarmalayıcısı ve ikon yok)', () => {
    render(
      <Field label="Başlık">
        {({ id }) => <input id={id} />}
      </Field>,
    )
    expect(document.querySelector('[data-slot="field-label-row"]')).toBeNull()
    expect(screen.queryByRole('button')).toBeNull()
  })

  it('çevirisi olmayan yardım anahtarı hiçbir şey çizmez (ham anahtar görünmez)', () => {
    render(
      <Field label="Başlık" help="inc.help.boyle.bir.alan.yok">
        {({ id }) => <input id={id} />}
      </Field>,
    )
    expect(screen.queryByRole('button')).toBeNull()
    expect(document.body.textContent).not.toContain('inc.help.boyle')
  })
})

describe('CollapsibleSection — geriye uyumlu rozet', () => {
  it('rozet her iki durumda görünür; ipucu yalnız kapalıyken; data-slot ve aria-expanded korunur', () => {
    const onOpenChange = vi.fn()
    const { rerender } = render(
      <CollapsibleSection open={false} onOpenChange={onOpenChange} icon={BarChart3} label="Ayrıntılı döküm" hint="Göstermek için açın"
        badge="3" toggleLabel="Dökümü göster">
        <p>içerik</p>
      </CollapsibleSection>,
    )
    const trigger = document.querySelector('[data-slot="stats-toggle"]')
    expect(trigger).toHaveAttribute('aria-expanded', 'false')
    expect(trigger).toHaveAttribute('aria-label', 'Dökümü göster')
    expect(document.querySelector('[data-slot="stats-toggle-badge"]').textContent).toBe('3')
    expect(document.querySelector('[data-slot="stats-toggle-icon"]')).not.toBeNull()
    expect(trigger.textContent).toContain('Göstermek için açın')
    expect(screen.queryByText('içerik')).toBeNull()
    fireEvent.click(trigger)
    expect(onOpenChange).toHaveBeenCalledWith(true)
    rerender(
      <CollapsibleSection open onOpenChange={onOpenChange} icon={BarChart3} label="Ayrıntılı döküm" hint="Göstermek için açın"
        badge="3" toggleLabel="Dökümü gizle">
        <p>içerik</p>
      </CollapsibleSection>,
    )
    expect(trigger).toHaveAttribute('aria-expanded', 'true')
    expect(document.querySelector('[data-slot="stats-toggle-badge"]')).not.toBeNull()
    expect(trigger.textContent).not.toContain('Göstermek için açın')
    expect(screen.getByText('içerik')).toBeTruthy()
  })

  it('rozet verilmezse çizilmez (eski kullanım aynen)', () => {
    render(
      <CollapsibleSection open={false} onOpenChange={() => {}} label="İstatistikler">
        <p>x</p>
      </CollapsibleSection>,
    )
    expect(document.querySelector('[data-slot="stats-toggle-badge"]')).toBeNull()
    expect(document.querySelector('[data-slot="stats-toggle-icon"]')).toBeNull()
    expect(document.querySelector('[data-slot="stats-toggle"]')).not.toBeNull()
  })
})
