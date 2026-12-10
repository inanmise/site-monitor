import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import {
  ADMIN_TABS, GUIDE_HEADING_MAX, SETTINGS_GLOBAL_ONLY, SETTINGS_SECTIONS, adminItems, guideItems, parseGuideHeadings,
  settingsItems, viewItems,
} from '../components/palette/paletteLocal.js'

/**
 * Komut paletinin istemci kaynakları (2026-12-03, D1). Ayarlar / Yönetim tabloları ağır ekranların BİLİNÇLİ kopyasıdır —
 * bu kapı iki kaynağı okuyup sırayı, etiket anahtarlarını, grupları ve görünürlük kurallarını karşılaştırır.
 */
const SRC = path.resolve(__dirname, '..')
const read = (r) => fs.readFileSync(path.join(SRC, r), 'utf8')
const t = (k) => k

/** AdminSettings.jsx GROUPS → [{ id, labelKey, groupKey }] (yorum satırları atlanır). */
function settingsFromSource() {
  const src = read('components/admin/AdminSettings.jsx')
  const start = src.indexOf('const GROUPS = [')
  const end = src.indexOf('export const SECTIONS', start)
  expect(start).toBeGreaterThan(-1)
  expect(end).toBeGreaterThan(start)
  const out = []
  let group = null
  for (const line of src.slice(start, end).split(/\r?\n/)) {
    if (line.trim().startsWith('//')) continue
    const g = /\{\s*id:\s*'([^']+)',\s*labelKey:\s*'([^']+)',\s*sections:/.exec(line)
    if (g) { group = g[2]; continue }
    const s = /\{\s*id:\s*'([^']+)',\s*labelKey:\s*'([^']+)',\s*icon:/.exec(line)
    if (s) out.push({ id: s[1], labelKey: s[2], groupKey: group })
  }
  return out
}

function globalOnlyFromSource() {
  const src = read('components/admin/AdminSettings.jsx')
  const m = /const GLOBAL_ONLY_SECTIONS = new Set\(\[([\s\S]*?)\]\)/.exec(src)
  expect(m).not.toBeNull()
  return [...m[1].matchAll(/'([^']+)'/g)].map((x) => x[1]).sort()
}

/** AdminPanel.jsx TAB_GROUPS → [{ id, labelKey, groupKey, adminOnly, perm }]. */
function adminTabsFromSource() {
  const src = read('components/admin/AdminPanel.jsx')
  const start = src.indexOf('const TAB_GROUPS = [')
  const end = src.indexOf('export default function AdminPanel', start)
  expect(start).toBeGreaterThan(-1)
  const out = []
  let group = null
  for (const line of src.slice(start, end).split(/\r?\n/)) {
    if (line.trim().startsWith('//')) continue
    const g = /groupKey:\s*'([^']+)'/.exec(line)
    if (g) { group = g[1]; continue }
    const tb = /\{\s*id:\s*'([^']+)',\s*labelKey:\s*'([^']+)',\s*adminOnly:\s*(true|false)(?:,\s*perm:\s*'([^']+)')?(?:,\s*globalViewer:\s*(true))?/.exec(line)
    if (tb) out.push({ id: tb[1], labelKey: tb[2], groupKey: group, adminOnly: tb[3] === 'true', ...(tb[4] ? { perm: tb[4] } : {}),
      ...(tb[5] ? { globalViewer: true } : {}) })
  }
  return out
}

describe('eşitlik kapısı: palet tabloları = ekranların tabloları', () => {
  it('Ayarlar bölümleri (sıra, etiket, grup) AdminSettings GROUPS ile aynı', () => {
    const fromSource = settingsFromSource()
    expect(fromSource.length).toBeGreaterThan(20)
    expect(SETTINGS_SECTIONS.map((s) => ({ ...s }))).toEqual(fromSource)
  })

  it('GLOBAL_ONLY bölümleri AdminSettings ile aynı', () => {
    expect([...SETTINGS_GLOBAL_ONLY].sort()).toEqual(globalOnlyFromSource())
  })

  it('Yönetim alt sekmeleri (sıra, etiket, grup, adminOnly, izin) AdminPanel TAB_GROUPS ile aynı', () => {
    const fromSource = adminTabsFromSource()
    expect(fromSource.length).toBeGreaterThan(5)
    expect(ADMIN_TABS.map((a) => ({ ...a }))).toEqual(fromSource)
  })
})

describe('settingsItems / adminItems', () => {
  it('boş sorgu ya da görünmeyen sekme → hiç satır', () => {
    expect(settingsItems({ t, needle: '', settingsVisible: true, globalAdmin: true })).toEqual([])
    expect(settingsItems({ t, needle: 'smtp', settingsVisible: false, globalAdmin: true })).toEqual([])
    expect(adminItems({ t, needle: 'teams', adminVisible: false, systemRole: 'ADMIN', canView: () => true, permsLoaded: true })).toEqual([])
  })

  it('GLOBAL_ONLY bölüm yalnız globalAdmin === true iken (bilinmiyorsa gizli)', () => {
    const ids = (g) => settingsItems({ t, needle: 'navsmtp', settingsVisible: true, globalAdmin: g }).map((x) => x.id)
    expect(ids(true)).toEqual(['smtp'])
    expect(ids(false)).toEqual([])
    expect(ids(undefined)).toEqual([])
    const row = settingsItems({ t, needle: 'navthemes', settingsVisible: true, globalAdmin: false })[0]
    expect(row).toMatchObject({ kind: 'setting', id: 'themes', tab: 'settings', params: { sec: 'themes' } })
  })

  it('adminOnly yalnız ADMIN rolüne; izinli sekme yalnız anlık görüntü + izin varken', () => {
    const ids = (o) => adminItems({ t, needle: 'tab', adminVisible: true, ...o }).map((x) => x.id)
    expect(ids({ systemRole: 'ADMIN', canView: () => true, permsLoaded: true })).toContain('thresholds')
    expect(ids({ systemRole: 'TEAM_ADMIN', canView: () => true, permsLoaded: true })).not.toContain('thresholds')
    // Ayrıcalıklı erişim (Y2) yalnız global görüntüleyiciye: global yönetici ya da AUDIT; kapsamlı müdür görmez
    const priv = (o) => adminItems({ t, needle: 'privileged', adminVisible: true, canView: () => true, permsLoaded: true, ...o }).map((r) => r.id)
    expect(priv({ systemRole: 'ADMIN', globalAdmin: true })).toContain('privileged')
    expect(priv({ systemRole: 'AUDIT' })).toContain('privileged')
    expect(priv({ systemRole: 'ADMIN', globalAdmin: false })).not.toContain('privileged')
    expect(priv({ systemRole: 'ADMIN' })).not.toContain('privileged')
    const fwd = (o) => adminItems({ t, needle: 'fwd', adminVisible: true, systemRole: 'USER', ...o }).map((x) => x.id)
    expect(fwd({ canView: (r) => r === 'alerts.forwards', permsLoaded: true })).toEqual(['forwards'])
    expect(fwd({ canView: () => false, permsLoaded: true })).toEqual([])
    expect(fwd({ canView: () => true, permsLoaded: false })).toEqual([])
    expect(fwd({ canView: undefined, permsLoaded: true })).toEqual([])
  })
})

describe('viewItems', () => {
  const tabs = [{ id: 'alerthistory', label: 'Alarm Geçmişi' }, { id: 'admin-users', label: 'X' }]
  const viewsFor = (k) => {
    if (k === 'alerthistory') return [{ name: 'Kritik', params: { level: 'CRITICAL' } }, null, { name: 5 }]
    if (k === 'admin-users') return [{ name: 'Durum tabanlı', params: {} }]
    return []
  }
  it('görünür sekmelerin kayıtlı görünümleri; durum-tabanlı liste ve bozuk kayıtlar atlanır; atan viewsFor güvenli', () => {
    expect(viewItems({ needle: '', tabs, viewsFor }))
      .toEqual([{ kind: 'view', id: 'alerthistory:Kritik', label: 'Kritik', sub: 'Alarm Geçmişi', tab: 'alerthistory', params: { level: 'CRITICAL' } }])
    expect(viewItems({ needle: 'alarm', tabs, viewsFor })).toHaveLength(1)
    expect(viewItems({ needle: 'yok', tabs, viewsFor })).toEqual([])
    expect(viewItems({ needle: '', tabs, viewsFor: () => { throw new Error('x') } })).toEqual([])
    expect(viewItems({ needle: '', tabs, viewsFor: null })).toEqual([])
  })
})

describe('parseGuideHeadings / guideItems', () => {
  it('yalnız numaralı ### başlıkları; #### ve numarasız alınmaz; biçim işaretleri temizlenir', () => {
    const md = ['# Kılavuz', '## 10. İzleme', '### 10.12 Nabız **İzleme**', '#### 10.12.1 Alt', '### Numarasız',
      '###10.1 Boşluksuz', '### 14.16.2 Üç düzey', `### 9.9 ${'x'.repeat(400)}`, '\r', '### 1.2 `kod` başlık'].join('\r\n')
    expect(parseGuideHeadings(md)).toEqual([
      { number: '10.12', title: 'Nabız İzleme' },
      { number: '14.16.2', title: 'Üç düzey' },
      { number: '1.2', title: 'kod başlık' },
    ])
    expect(parseGuideHeadings(null)).toEqual([])
    expect(parseGuideHeadings('')).toEqual([])
  })

  it(`en çok ${GUIDE_HEADING_MAX} başlık okunur (sınırlı)`, () => {
    const md = Array.from({ length: GUIDE_HEADING_MAX + 50 }, (_, i) => `### 1.${i % 999} Başlık ${i}`).join('\n')
    expect(parseGuideHeadings(md)).toHaveLength(GUIDE_HEADING_MAX)
  })

  it('en az iki karakter; başlık ya da numara eşleşir; liste değilse boş', () => {
    const headings = [{ number: '10.12', title: 'Nabız İzleme' }, { number: '14.16', title: 'Bakım Pencereleri' }]
    expect(guideItems({ needle: 'n', headings })).toEqual([])
    expect(guideItems({ needle: 'nabız', headings }))
      .toEqual([{ kind: 'guide', id: '10.12', label: 'Nabız İzleme', sub: '§10.12', section: '10.12' }])
    expect(guideItems({ needle: '14.16', headings }).map((x) => x.id)).toEqual(['14.16'])
    expect(guideItems({ needle: 'bakım', headings: null })).toEqual([])
  })

  it('gerçek kılavuzlardan (TR + EN) başlık çıkar ve her biri çekmecenin bölüm deseniyle bulunabilir', () => {
    for (const f of ['assets/whitepaper.md', 'assets/whitepaper.en.md']) {
      const md = read(f)
      const list = parseGuideHeadings(md)
      expect(list.length).toBeGreaterThan(50)
      for (const h of list.slice(0, 40)) expect(md).toMatch(new RegExp(`^###\\s+${h.number.replace(/\./g, '\\.')}\\s`, 'm'))
    }
  })
})
