import { describe, it, expect, vi, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { render, screen, waitFor, fireEvent } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Kuantum paket K-A (2026-12-25): geniş ölçüm — grup matrisi, eski Kyber taslağı, HRR, yük dengeleyici düğümleri, PQ
 * imzalı sertifikalar. Model listeleri Java kaynağıyla birebir; bilinmeyen asla yeşil; HRR asla "PQ yok" değil.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ measurePqDeep: vi.fn() }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'
import {
  PQ_DEEP_MAX_AGE_DAYS, PQ_DRAFT_GROUP, PQ_GROUPS, PQ_GROUP_STATUSES, PQ_NODE_STATUSES, PQ_SIGNATURE_FAMILIES,
  deepParts, deepStale, deepText, groupsSummaryView, groupsView, mergeDeep, nodesTone, nodesView, pqSignatureOf,
} from '../components/pqc/pqDeepModel.js'
import { PQC_REASONS } from '../components/pqc/pqcModel.js'
import { pqDeepRows } from '../components/certmodal/sslModel.js'
import PqDeepLine from '../components/pqc/PqDeepLine.jsx'
import PqSignatureBadge from '../components/pqc/PqSignatureBadge.jsx'
import PqGroupsCard from '../components/pqc/PqGroupsCard.jsx'
import PqDeepMeasure from '../components/pqc/PqDeepMeasure.jsx'

const CRYPTO = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/crypto')
const read = (f) => fs.readFileSync(path.join(CRYPTO, f), 'utf8')
/** `List<String> NAME = List.of(A, B, …)` (çok satırlı da olur) → sabit adları. */
const javaList = (src, name) => {
  const m = src.match(new RegExp(`List<String> ${name} = List\\.of\\(([^)]*)\\)`))
  expect(m, name).toBeTruthy()
  return m[1].split(',').map((s) => s.trim()).filter(Boolean)
}
const javaConst = (src, id) => {
  const m = src.match(new RegExp(`String ${id} = "([^"]+)"`))
  expect(m, id).toBeTruthy()
  return m[1]
}
const javaInt = (src, id) => Number(src.match(new RegExp(`int ${id} = (\\d+)`))[1])

const t = (k, ...a) => {
  const v = TR[k]
  if (typeof v !== 'string') return k
  return v.replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)]))
}
const slot = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const slots = (s, root = document) => [...root.querySelectorAll(`[data-slot="${s}"]`)]

const groups = (over = {}, extra = {}) => ({
  pq_groups: {
    status: 'ok',
    groups: { X25519MLKEM768: 'yes', SecP256r1MLKEM768: 'no', SecP384r1MLKEM1024: 'no', MLKEM1024: 'unknown', ...over },
    draft: 'no',
    hrr: false,
    ...extra,
  },
})
const node = (ip, level, group = null) => ({ ip, level, tls13: true, kex: level === 'READY' ? 'SUPPORTED' : 'NOT_SUPPORTED', group })
const nodes = (list, extra = {}) => ({ pq_nodes: { status: 'ok', total: list.length, nodes: list, ...extra } })

describe('pqDeepModel ↔ Java kaynakları', () => {
  it('grup / durum / düğüm / aile listeleri Java ile aynı sırada', () => {
    const gm = read('PqGroupMatrix.java')
    expect(javaList(gm, 'GROUPS').map((id) => javaConst(gm, id))).toEqual(PQ_GROUPS)
    expect(javaList(gm, 'STATUSES').map((id) => javaConst(gm, id))).toEqual(PQ_GROUP_STATUSES)
    expect(javaConst(gm, 'G_DRAFT')).toBe(PQ_DRAFT_GROUP)
    const df = read('PqDeepFacts.java')
    expect(javaList(df, 'NODE_STATUSES').map((id) => javaConst(df, id))).toEqual(PQ_NODE_STATUSES)
    expect(javaInt(df, 'DEEP_MAX_AGE_DAYS')).toBe(PQ_DEEP_MAX_AGE_DAYS)
    const sa = read('PqSignatureAlgs.java')
    expect(javaList(sa, 'FAMILIES').map((id) => javaConst(sa, id))).toEqual(PQ_SIGNATURE_FAMILIES)
  })

  it('yeni hazırlık nedenleri Java listesinin sonuna eklendi (sıra kalıcı) ve her birinin metni var', () => {
    expect(PQC_REASONS.slice(-4)).toEqual(['LARGE_HELLO_DROPPED', 'PQ_DRAFT_GROUP', 'PQ_NODE_NOT_READY', 'PQ_NODE_UNMEASURED'])
    for (const dict of [TR, EN]) {
      for (const r of ['PQ_DRAFT_GROUP', 'PQ_NODE_NOT_READY', 'PQ_NODE_UNMEASURED']) {
        expect(dict[`pqc.reason.${r}`], r).toBeTruthy()
      }
    }
  })

  it('model ve SSL satırlarının kullandığı her anahtar TR + EN sözlükte var', () => {
    const keys = [
      'pqd.noTls13', 'pqd.groupsFailed', 'pqd.groups', 'pqd.groupsPartial', 'pqd.groupsNone', 'pqd.groupsNonePartial',
      'pqd.draft', 'pqd.draftOnly', 'pqd.hrr', 'pqd.nodes', 'pqd.nodesProxy', 'pqd.nodesUnmeasured',
      'sslv.pqgroups.accepted', 'sslv.pqgroups.acceptedPartial', 'sslv.pqgroups.none', 'sslv.pqgroups.nonePartial',
      'sslv.pqgroups.noTls13', 'sslv.pqgroups.failed', 'sslv.pqgroups.item.yes', 'sslv.pqgroups.item.no',
      'sslv.pqgroups.item.unknown', 'sslv.pqdraft.only', 'sslv.pqdraft.also', 'sslv.pqhrr.yes', 'sslv.pqnodes.proxy',
      'sslv.pqnodes.unresolved', 'sslv.pqnodes.blocked', 'sslv.pqnodes.single', 'sslv.pqnodes.risk', 'sslv.pqnodes.ok',
      'sslv.pqnodes.unknown', 'sslv.pqnodes.item.READY', 'sslv.pqnodes.item.RISK', 'sslv.pqnodes.item.UNKNOWN',
      'sslv.pqdeep.stale', 'pqsig.badge', 'pqsig.unverified',
    ]
    for (const dict of [TR, EN]) for (const k of keys) expect(dict[k], k).toBeTruthy()
  })
})

describe('groupsView', () => {
  it('alan yoksa null; bilinmeyen değerler unknown; durum dışı değer failed', () => {
    expect(groupsView({})).toBeNull()
    expect(groupsView({ pq_groups: 'x' })).toBeNull()
    const v = groupsView({ pq_groups: { status: 'garip', groups: { X25519MLKEM768: 'belki' } } })
    expect(v.status).toBe('failed')
    expect(v.groups.map((g) => g.state)).toEqual(['unknown', 'unknown', 'unknown', 'unknown'])
    expect(v.accepted).toEqual([])
    expect(v.hrr).toBeNull()
  })

  it('kabul edilen gruplar sırayla; yalnız taslak kuralı sunucuyla aynı', () => {
    const v = groupsView(groups({ SecP384r1MLKEM1024: 'yes' }))
    expect(v.accepted).toEqual(['X25519MLKEM768', 'SecP384r1MLKEM1024'])
    expect(v.draftOnly).toBe(false)
    const d = groupsView(groups({ X25519MLKEM768: 'no', MLKEM1024: 'no' }, { draft: 'yes' }))
    expect(d.draftOnly).toBe(true)
    // X25519MLKEM768 bilinmiyorsa "yalnız taslak" denmez (bilinmeyen asla hüküm değil).
    expect(groupsView(groups({ X25519MLKEM768: 'unknown', MLKEM1024: 'no' }, { draft: 'yes' })).draftOnly).toBe(false)
    // Taslak + standart grup → yalnız bilgi.
    expect(groupsView(groups({}, { draft: 'yes' })).draftOnly).toBe(false)
  })

  it('HRR: pq_hrr önce, yoksa harita içindeki hrr', () => {
    expect(groupsView({ ...groups({}, { hrr: false }), pq_hrr: true }).hrr).toBe(true)
    expect(groupsView(groups({}, { hrr: true })).hrr).toBe(true)
  })
})

describe('nodesView / nodesTone — en kötü düğüm, ölçülemeyen asla yeşil', () => {
  it('3 düğümden 2 hazır 1 riskli → warn', () => {
    const v = nodesView(nodes([node('10.0.0.1', 'READY'), node('10.0.0.2', 'READY'), node('10.0.0.3', 'RISK')]))
    expect([v.ready, v.risk, v.unmeasured, v.total, v.measured, v.allReady]).toEqual([2, 1, 0, 3, true, false])
    expect(nodesTone(v)).toBe('warn')
  })
  it('hepsi hazır → ok; biri ölçülemedi → unknown', () => {
    expect(nodesTone(nodesView(nodes([node('a', 'READY'), node('b', 'READY')])))).toBe('ok')
    expect(nodesTone(nodesView(nodes([node('a', 'READY'), node('b', 'UNKNOWN')])))).toBe('unknown')
  })
  it('listelenmeyen adresler ölçülemeyen sayılır (kısmi)', () => {
    const v = nodesView({ pq_nodes: { status: 'partial', total: 4, nodes: [node('a', 'READY'), node('b', 'READY')] } })
    expect(v.unmeasured).toBe(2)
    expect(v.allReady).toBe(false)
    expect(nodesTone(v)).toBe('unknown')
  })
  it('tek adres / vekil → ölçülmüş sayılmaz, ton unknown; bozuk düzey UNKNOWN', () => {
    expect(nodesView({ pq_nodes: { status: 'single', total: 1, nodes: [node('a', 'READY')] } }).measured).toBe(false)
    expect(nodesTone(nodesView({ pq_nodes: { status: 'proxy', total: 0, nodes: [] } }))).toBe('unknown')
    expect(nodesView(nodes([{ ip: 'a', level: 'harika' }, node('b', 'READY')])).nodes[0].level).toBe('UNKNOWN')
    expect(nodesTone(null)).toBe('unknown')
  })
})

describe('pqSignatureOf / deepStale / mergeDeep / groupsSummaryView', () => {
  it('PQ imza: etiket yoksa null; aile listede değilse null; doğrulanabilir üç durumlu', () => {
    expect(pqSignatureOf({})).toBeNull()
    expect(pqSignatureOf({ pq_signature: 'ML-DSA-65', pq_signature_family: 'ML-DSA', pq_signature_verifiable: true }))
      .toEqual({ label: 'ML-DSA-65', family: 'ML-DSA', verifiable: true })
    expect(pqSignatureOf({ pq_signature: 'X', pq_signature_family: 'Dilithium' }).family).toBeNull()
    expect(pqSignatureOf({ pq_signature: 'SLH-DSA-SHA2-128f', pq_signature_verifiable: 'no' }).verifiable).toBeNull()
  })

  it('eski ölçüm: sunucu bayrağı önce, yoksa 8 günden eski; okunamayan tarih eski değil', () => {
    const now = Date.parse('2026-12-24T10:00:00Z')
    expect(deepStale({ pq_deep_stale: true }, now)).toBe(true)
    expect(deepStale({ pq_deep_stale: false, pq_deep_at: '2020-01-01T00:00:00Z' }, now)).toBe(false)
    expect(deepStale({ pq_deep_at: '2026-12-16T10:00:00Z' }, now)).toBe(false)
    expect(deepStale({ pq_deep_at: '2026-12-16T09:59:00Z' }, now)).toBe(true)
    expect(deepStale({ pq_deep_at: 'bozuk' }, now)).toBe(false)
  })

  it('mergeDeep yalnız derin alanları katar, diğerlerini korur', () => {
    const merged = mergeDeep({ domain: 'a.example.com', pq_kex_group: 'X25519MLKEM768', pq_deep_stale: true },
      { pq_groups: { status: 'ok' }, pq_nodes: null, pq_deep_at: '2026-12-25T08:00:00Z', domain: 'baska' })
    expect(merged.domain).toBe('a.example.com')
    expect(merged.pq_kex_group).toBe('X25519MLKEM768')
    expect(merged.pq_groups).toEqual({ status: 'ok' })
    expect(merged.pq_nodes).toBeNull()
    expect(merged.pq_deep_stale).toBe(false)
    expect(mergeDeep(null, {})).toBeNull()
  })

  it('özet: alan yoksa null; eksik sayı null (0 değil)', () => {
    expect(groupsSummaryView({})).toBeNull()
    const v = groupsSummaryView({ pq_groups: { measured: 5, groups: { X25519MLKEM768: { yes: 4, no: 1 } }, nodes: { measured: 2 } } })
    expect(v.measured).toBe(5)
    expect(v.stale).toBeNull()
    expect(v.groups[0]).toEqual({ name: 'X25519MLKEM768', yes: 4, no: 1, unknown: null })
    expect(v.groups[1].yes).toBeNull()
    expect(v.nodes.allReady).toBeNull()
  })
})

describe('deepParts — toplu tarama / tedarikçi satırı', () => {
  it('kabul edilen gruplar bilgi (yeşil değil); taslak uyarı; HRR bilgi', () => {
    const parts = deepParts({ ...groups({}, { draft: 'yes', hrr: true }) })
    expect(parts.map((p) => [p.key, p.tone])).toEqual([['pqd.groups', 'muted'], ['pqd.draft', 'warn'], ['pqd.hrr', 'muted']])
    expect(deepText({ ...groups({}, { draft: 'yes', hrr: true }) }, t)).toBe('gruplar: X25519MLKEM768 · eski Kyber taslağı da kabul ediliyor · HelloRetryRequest')
  })
  it('yalnız taslak → draftOnly uyarı; ölçüm başarısız → bilinmiyor; TLS 1.3 yok → bilgi', () => {
    expect(deepParts(groups({ X25519MLKEM768: 'no', MLKEM1024: 'no' }, { draft: 'yes' })).map((p) => p.key))
      .toEqual(['pqd.groupsNone', 'pqd.draftOnly'])
    expect(deepParts({ pq_groups: { status: 'failed' } })[0]).toMatchObject({ key: 'pqd.groupsFailed', tone: 'unknown' })
    expect(deepParts({ pq_groups: { status: 'no_tls13' } })[0]).toMatchObject({ key: 'pqd.noTls13', tone: 'muted' })
  })
  it('düğümler: hazır olmayan uyarı, vekil / çözülemeyen bilinmiyor, alan yok → boş', () => {
    expect(deepParts(nodes([node('a', 'READY'), node('b', 'RISK')]))[0]).toMatchObject({ key: 'pqd.nodes', args: [1, 2], tone: 'warn' })
    expect(deepParts({ pq_nodes: { status: 'proxy', total: 0, nodes: [] } })[0]).toMatchObject({ key: 'pqd.nodesProxy', tone: 'unknown' })
    expect(deepParts({ pq_nodes: { status: 'blocked', total: 0, nodes: [] } })[0]).toMatchObject({ key: 'pqd.nodesUnmeasured' })
    expect(deepParts({})).toEqual([])
  })
})

describe('pqDeepRows — SSL sekmesi satırları', () => {
  const now = Date.parse('2026-12-25T10:00:00Z')
  it('alan yoksa satır yok (bugünkü sayılar aynı kalır)', () => {
    expect(pqDeepRows({}, now)).toEqual([])
  })
  it('grup matrisi BİLGİ satırı + madde listesi; HRR asla uyarı değil', () => {
    const rows = pqDeepRows({ ...groups({}, { hrr: true }), pq_deep_at: '2026-12-25T08:00:00Z' }, now)
    const g = rows.find((r) => r.key === 'pqgroups')
    expect(g.status).toBe('info')
    expect(g.items.map((i) => i.state)).toEqual(['yes', 'no', 'no', 'unknown'])
    const h = rows.find((r) => r.key === 'pqhrr')
    expect(h.status).toBe('info')
  })
  it('yalnız taslak → uyarı; taslak + standart → bilgi', () => {
    const only = pqDeepRows(groups({ X25519MLKEM768: 'no', MLKEM1024: 'no' }, { draft: 'yes' }), now).find((r) => r.key === 'pqdraft')
    expect(only.status).toBe('warn')
    const also = pqDeepRows(groups({}, { draft: 'yes' }), now).find((r) => r.key === 'pqdraft')
    expect(also.status).toBe('info')
  })
  it('düğümler: hepsi hazır → ok; biri hazır değil → warn; ölçülemeyen → unknown; vekil → unknown', () => {
    const ok = pqDeepRows(nodes([node('a', 'READY'), node('b', 'READY')]), now)[0]
    expect([ok.status, ok.value]).toEqual(['ok', '2 / 2'])
    expect(pqDeepRows(nodes([node('a', 'READY'), node('b', 'RISK'), node('c', 'READY')]), now)[0].status).toBe('warn')
    expect(pqDeepRows(nodes([node('a', 'READY'), node('b', 'UNKNOWN')]), now)[0].status).toBe('unknown')
    expect(pqDeepRows({ pq_nodes: { status: 'proxy', total: 0, nodes: [] } }, now)[0].status).toBe('unknown')
  })
  it('8 günden eski ölçüm: satırlar bilgiye döner, "eski ölçüm" satırı eklenir', () => {
    const rows = pqDeepRows({ ...nodes([node('a', 'READY'), node('b', 'RISK')]), pq_deep_at: '2026-12-01T08:00:00Z' }, now)
    expect(rows.every((r) => r.status === 'info')).toBe(true)
    expect(rows.at(-1).key).toBe('pqdeep')
  })
})

describe('bileşenler', () => {
  beforeEach(() => vi.clearAllMocks())

  it('PqDeepLine: veri yoksa çizmez; parçalar ton taşır, metinler sarılır', () => {
    const { container, rerender } = render(<PqDeepLine row={{}} t={t} />)
    expect(slot('pq-deep-line', container)).toBeNull()
    rerender(<PqDeepLine row={{ ...groups({}, { draft: 'yes' }), ...nodes([node('a', 'READY'), node('b', 'RISK')]) }} t={t} />)
    const parts = slots('pq-deep-part', container)
    expect(parts.map((p) => p.getAttribute('data-tone'))).toEqual(['muted', 'warn', 'warn'])
    expect(parts.some((p) => p.getAttribute('data-tone') === 'ok')).toBe(false)
    expect(slot('pq-deep-line', container).className).toContain('[overflow-wrap:anywhere]')
  })

  it('PqSignatureBadge: imza yoksa çizmez; doğrulanamayan imza ikinci nötr rozet', () => {
    const { container, rerender } = render(<PqSignatureBadge sig={null} t={t} />)
    expect(slot('pq-signature', container)).toBeNull()
    rerender(<PqSignatureBadge sig={{ label: 'SLH-DSA-SHA2-128f', family: 'SLH-DSA', verifiable: false }} t={t} />)
    expect(slot('pq-signature', container).textContent).toContain('PQ imza · SLH-DSA-SHA2-128f')
    expect(slot('pq-signature', container).getAttribute('data-family')).toBe('SLH-DSA')
    expect(slot('pq-signature-unverified', container)).not.toBeNull()
    rerender(<PqSignatureBadge sig={{ label: 'ML-DSA-65', family: 'ML-DSA', verifiable: true }} t={t} />)
    expect(slot('pq-signature-unverified', container)).toBeNull()
    expect(slot('pq-signature', container).className).not.toMatch(/\btruncate\b/)
  })

  it('PqGroupsCard: alan yoksa çizilmez; ölçüm yoksa "henüz yok"; sayılar ve uyarı tonları', () => {
    const { container, rerender } = render(<PqGroupsCard data={{}} lang="tr" />)
    expect(slot('pqp-groups', container)).toBeNull()
    rerender(<PqGroupsCard data={{ pq_groups: { measured: 0, stale: 0, not_measured: 12, groups: {}, nodes: {} } }} lang="tr" />)
    expect(slot('pqp-groups-none', container)).not.toBeNull()
    rerender(<PqGroupsCard lang="tr" data={{ pq_groups: {
      measured: 10, stale: 1, not_measured: 2, no_tls13: 1, draft: 2, draft_only: 1, hrr: 3,
      groups: { X25519MLKEM768: { yes: 8, no: 1, unknown: 1 } },
      nodes: { measured: 4, all_ready: 2, some_risk: 1, some_unknown: 1, proxy: 2 },
    } }} />)
    expect(slots('pqp-groups-row', container).map((r) => r.getAttribute('data-group'))).toEqual(PQ_GROUPS)
    expect(slot('pqp-groups-draft', container).className).toContain('text-warning')
    expect(slot('pqp-groups-nodes', container).className).toContain('text-warning')
    expect(slot('pqp-groups-hrr', container).className).not.toContain('text-warning')
    expect(slot('pqp-groups-proxy', container)).not.toBeNull()
    // Eksik grup sayısı "—" (0 değil).
    expect(slots('pqp-groups-row', container)[1].textContent).toContain('—')
  })

  it('PqDeepMeasure: kendiliğinden ölçmez; düğmeyle ölçer, sonucu gösterir, düğüm seçimini yollar', async () => {
    api.measurePqDeep.mockResolvedValue({ success: true, data: {
      ...groups({}, { hrr: true }), ...nodes([node('10.0.0.1', 'READY'), node('10.0.0.2', 'RISK')]),
      pq_deep_at: new Date().toISOString(), stored: true,
    } })
    const { container } = render(<PqDeepMeasure domain="odeme.example.com" data={{ domain: 'odeme.example.com' }} />)
    expect(api.measurePqDeep).not.toHaveBeenCalled()
    expect(slot('pqc-cert-deep', container).getAttribute('data-state')).toBe('idle')
    fireEvent.click(slot('pqc-cert-deep-nodes', container))
    fireEvent.click(slot('pqc-cert-deep-run', container))
    await waitFor(() => expect(slot('pqc-cert-deep', container).getAttribute('data-state')).toBe('done'))
    expect(api.measurePqDeep).toHaveBeenCalledWith('odeme.example.com', { nodes: false })
    expect(slot('pqc-cert-deep-done', container)).not.toBeNull()
    expect(screen.getAllByText(/10\.0\.0\.2/).length).toBeGreaterThan(0)
  })

  it('PqDeepMeasure: 429 uyarı, 405 desteklenmiyor, cevapsız = sonuç bilinmiyor', async () => {
    const cases = [
      [{ success: false, status: 429, error: 'Çok sık' }, 'busy'],
      [{ success: false, status: 405 }, 'unsupported'],
      [{ success: false, status: 0, code: 'NETWORK_ERROR' }, 'unsure'],
      [{ success: false, status: 409, error: 'Manuel sertifika' }, 'failed'],
    ]
    for (const [res, kind] of cases) {
      api.measurePqDeep.mockResolvedValueOnce(res)
      const { container, unmount } = render(<PqDeepMeasure domain="a.example.com" data={{}} />)
      fireEvent.click(slot('pqc-cert-deep-run', container))
      await waitFor(() => expect(slot('pqc-cert-deep-error', container)?.getAttribute('data-kind')).toBe(kind))
      unmount()
    }
  })
})
