import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { render, screen } from './test-utils.jsx'
import { Shield } from 'lucide-react'
import CollapsibleSection from '../components/ui/CollapsibleSection.jsx'

/**
 * KAPI (2026-12-24, PR #317 CI: `weakalgo@tablet` 13 px yatay taşma). `CollapsibleSection` başlığının ikonu artık bir
 * `<span>` kutusunda (`stats-toggle-icon`); eskiden ilk span ETİKETTİ. `[&>span:first-of-type]` ile etiketi daraltan
 * çağıranlar (Zayıf algoritma raporu, Veri saklama ayarları) bu kuralı ikon kutusuna uyguladı — etiket `flex-none`
 * kaldı ve tablette satır taştı. Etiket `data-slot="stats-toggle-label"` taşır; çağıran onu hedefler.
 */
const SRC = path.resolve(__dirname, '..')

function walk(dir, acc = []) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    if (e.isDirectory()) {
      if (e.name === 'test' || e.name === 'assets' || e.name === 'shadcn') continue
      walk(path.join(dir, e.name), acc)
    } else if (/\.jsx?$/.test(e.name)) acc.push(path.join(dir, e.name))
  }
  return acc
}

describe('CollapsibleSection etiket kancası', () => {
  it('etiket span\'ı data-slot="stats-toggle-label" taşır, ikon kutusu ayrı', () => {
    render(<CollapsibleSection open={false} onOpenChange={() => {}} icon={Shield} label="Zayıf anahtarlar" hint="ipucu">
      <p>içerik</p>
    </CollapsibleSection>)
    const trigger = screen.getByRole('button')
    const label = trigger.querySelector('[data-slot="stats-toggle-label"]')
    expect(label).not.toBeNull()
    expect(label.textContent).toBe('Zayıf anahtarlar')
    expect(trigger.querySelector('[data-slot="stats-toggle-icon"]')).not.toBeNull()
    // İlk span ikon kutusu — etiketi `span:first-of-type` ile hedeflemek artık yanlış öğeyi seçer
    expect(trigger.querySelector(':scope > span').getAttribute('data-slot')).toBe('stats-toggle-icon')
  })

  it('hiçbir CollapsibleSection çağıranı etiketi span:first-of-type / first-child ile hedeflemez', () => {
    const offenders = []
    for (const f of walk(path.join(SRC, 'components'))) {
      const src = fs.readFileSync(f, 'utf8')
      if (!src.includes('CollapsibleSection')) continue
      if (/\[&>span:first-(of-type|child)\]/.test(src)) offenders.push(path.relative(SRC, f))
    }
    expect(offenders).toEqual([])
  })
})
