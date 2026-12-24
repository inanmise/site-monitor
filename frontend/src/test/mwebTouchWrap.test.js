import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/**
 * KAPI (2026-12-24, mweb incelemesi): dokunmatik hedefler ≥ 40 px (`pointer-coarse:`) ve ad / uzun metin KESİLMEZ.
 * jsdom yerleşim ölçmez; bu dosya düzeltilen sınıfları kaynakta sabitler (düzeltme geri alınırsa kırmızı):
 *  - Tüm Sertifikalar sütun başlığı düğmeleri, Alarm Geçmişi sütun süzgeci / sıralama / toplu çubuk düğmeleri,
 *    haftalık rapor süzgeç çipleri, görsel paneli "engellendi" bağlantısı → dokunmatikte 40 px;
 *  - Alarm hedefi (kart + tablo) `line-clamp` ile iki satıra kırpılmaz;
 *  - Kullanıcı menüsünde ad, ikinci satır ve takım satırı sarar; tetikleyici kart ad sarınca uzar;
 *  - Etkin süzgeç çiplerinin etiketi (Alarm Geçmişi, Envanter, 7/24 konsolu, Tüm Sertifikalar) sarar.
 */
const SRC = path.resolve(__dirname, '..')
const read = (rel) => fs.readFileSync(path.join(SRC, rel), 'utf8')

/** `className` değerlerinden `needle` içeren satırları döner (yalnız sınıf dizgeleri — yorumlar sayılmaz). */
const linesWith = (src, needle) => src.split('\n').filter((l) => l.includes(needle) && /className|const CHIP/.test(l))

describe('mweb dokunmatik hedefler (2026-12-24)', () => {
  it('Tüm Sertifikalar: durum süzgeci ve sıralama başlığı dokunmatikte 40 px', () => {
    const src = read('components/CertificatesTable.jsx')
    const header = linesWith(src, '-ml-2 h-7 gap-1 px-2 font-medium')
    expect(header.length).toBe(2)
    for (const l of header) expect(l).toContain('pointer-coarse:h-10')
  })

  it('Alarm Geçmişi tablosu: sütun süzgeci simgesi 40 px kare, sıralama düğmesi 40 px', () => {
    const src = read('components/admin/alerts/AlertLists.jsx')
    expect(src).toContain("cn('size-7 pointer-coarse:size-10'")
    const sort = linesWith(src, "-ml-2 h-8 gap-1 px-2 text-[length:inherit] font-semibold tracking-wide uppercase")
    expect(sort.length).toBe(1)
    expect(sort[0]).toContain('pointer-coarse:h-10')
  })

  it('Alarm Geçmişi toplu işlem çubuğu: dört düğme de dokunmatikte 40 px', () => {
    const src = read('components/admin/AlertHistory.jsx')
    const bulk = src.split('\n').filter((l) => /onClick=\{\(\) => (bulkAction\(|setSelected\(new Set\(\)\))/.test(l) && l.includes('size="sm"'))
    expect(bulk.length).toBe(4)
    for (const l of bulk) expect(l).toContain('className="h-9 pointer-coarse:h-10"')
  })

  it('Haftalık rapor süzgeç çipi dokunmatikte 40 px', () => {
    const src = read('components/weekly/WeeklyListExtras.jsx')
    const chip = linesWith(src, 'h-8 flex-none rounded-full border px-3 text-xs font-medium')
    expect(chip.length).toBe(1)
    expect(chip[0]).toContain('pointer-coarse:h-10')
  })

  it('Görsel paneli "engellendi" bağlantı düğmesi dokunmatikte 40 px', () => {
    const src = read('components/techerror/capture/CaptureParts.jsx')
    expect(src).toContain('className="h-auto w-fit p-0 pointer-coarse:min-h-10 pointer-coarse:px-2"')
  })
})

describe('mweb ad ve uzun metin kesilmez (2026-12-24)', () => {
  it('Alarm hedefi kart ve tabloda iki satıra kırpılmaz (line-clamp yok, sarar)', () => {
    const src = read('components/admin/alerts/AlertLists.jsx')
    const targets = src.split('\n').filter((l) => l.includes('{a.domain}</span>'))
    expect(targets.length).toBe(3)
    for (const l of targets) {
      expect(l).toContain('data-slot="alert-target"')
      expect(l).toContain('[overflow-wrap:anywhere]')
      expect(l).not.toContain('line-clamp')
      expect(l).not.toContain('truncate')
    }
  })

  it('Kullanıcı menüsü: ad, ikinci satır ve takım satırı truncate taşımaz; tetikleyici kart ad sarınca uzar', () => {
    const src = read('components/nav/NavUser.jsx')
    for (const slot of ['user-menu-name', 'user-menu-trigger-name', 'user-menu-team-line']) {
      const lines = src.split('\n').filter((l) => l.includes(`data-slot="${slot}"`))
      expect(lines.length, slot).toBeGreaterThan(0)
      for (const l of lines) {
        expect(l, slot).toContain('[overflow-wrap:anywhere]')
        expect(l, slot).not.toMatch(/(^|[\s"'])truncate([\s"']|$)/)
      }
    }
    expect(src).toContain("'h-auto min-h-12 group-data-[collapsible=icon]:min-h-0'")
    expect(src).toMatch(/<TeamBadge[^>]*\bwrap\b/)
  })

  it('Etkin süzgeç çipleri: etiket sarar (truncate / sabit azami genişlik yok), çip çok satırda rounded-md', () => {
    const files = [
      'components/admin/alerts/AlertToolbar.jsx',
      'components/inventory/InventoryToolbar.jsx',
      'components/noc/console/NocConsole.jsx',
      'components/certtable/CertTableToolbar.jsx',
    ]
    for (const rel of files) {
      const src = read(rel)
      const labels = src.split('\n').filter((l) => l.includes('data-slot="filter-chip-label"'))
      expect(labels.length, rel).toBe(1)
      expect(labels[0], rel).toContain('[overflow-wrap:anywhere]')
      expect(labels[0], rel).not.toContain('truncate')
      expect(labels[0], rel).not.toContain('max-w-[16rem]')
    }
    for (const rel of files.slice(0, 3)) {
      const src = read(rel)
      const badge = src.split('\n').find((l) => l.includes('<Badge') && /data-filter|data-slot="inv-chip"/.test(l))
      expect(badge, rel).toContain('whitespace-normal')
      expect(badge, rel).toContain('overflow-visible')
      expect(badge, rel).toContain('rounded-md')
      expect(badge, rel).toContain('h-auto')
      expect(badge, rel).not.toContain('rounded-full')
    }
    const chip = read('components/certtable/CertTableToolbar.jsx').split('\n').find((l) => l.startsWith('const CHIP ='))
    expect(chip).toContain('whitespace-normal')
    expect(chip).toContain('rounded-md')
    expect(chip).toContain('pointer-coarse:min-h-10')
    expect(chip).not.toContain('rounded-full')
  })
})
