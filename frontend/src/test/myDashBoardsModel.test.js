import { describe, it, expect, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import {
  ACTIVE_KEY, DOC_MAX_BYTES, EMPTY_UNDO, IMPORT_MAX_BYTES, MAIN_ID, MAX_DASHBOARDS, NAME_MAX, SHARE_MAX_CHARS, TEAM_PREFIX,
  TV_BOARDS_KEY, UNDO_MAX, boardsLost, boardsOf, composeDoc, copyName, docBytes, exportBoard, exportFileName, knownIdsOf,
  lastRedo, lastUndo, moveBoard, nameProblem, newBoardId, nextBoardId, normalizeName, parseImport, parseShareValue,
  readStoredActive, readTvBoards, redoPop, resolveActive, sameBoardsDoc, shareUrl, shareValue, splitDoc, tvBoardSequence,
  undoPop, undoPush, writeStoredActive, writeTvBoards,
} from '../components/mydash/dashboardsModel.js'
import { teamBoardOf } from '../components/mydash/useTeamDashboards.js'
import { scopeChipsOf } from '../components/mydash/scopeLabels.js'
import { PERSONAL_PREFIXES } from '../utils/personalStorage.js'
import { personalContentOf } from '../components/mydash/personalModel.js'

const JAVA = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/UserPreferencesService.java')
const W = (id, type = 'activity', size = 'md') => ({ id, type, size })

describe('kişisel panolar — sunucuyla aynı sınırlar', () => {
  const src = fs.readFileSync(JAVA, 'utf8')
  it('en çok pano, ad uzunluğu, belge boyutu Java ile aynı', () => {
    expect(src).toMatch(new RegExp(`MAX_DASHBOARDS\\s*=\\s*${MAX_DASHBOARDS}\\b`))
    expect(src).toMatch(new RegExp(`MAX_DASHBOARD_NAME\\s*=\\s*${NAME_MAX}\\b`))
    expect(DOC_MAX_BYTES).toBe(64 * 1024)
    expect(IMPORT_MAX_BYTES).toBe(64 * 1024)
    expect(UNDO_MAX).toBe(20)
    expect(SHARE_MAX_CHARS).toBe(2048)
  })
  it('tarayıcı anahtarları kişisel depolamada (çıkışta silinir)', () => {
    expect(PERSONAL_PREFIXES).toContain(ACTIVE_KEY)
    expect(PERSONAL_PREFIXES).toContain(TV_BOARDS_KEY)
  })
})

describe('nameProblem / normalizeName', () => {
  it('boş, uzun ve yasak karakter', () => {
    expect(nameProblem('')).toBe('empty')
    expect(nameProblem('   ')).toBe('empty')
    expect(nameProblem(null)).toBe('empty')
    expect(nameProblem('a'.repeat(NAME_MAX))).toBeNull()
    expect(nameProblem('a'.repeat(NAME_MAX + 1))).toBe('tooLong')
    // Kod noktası sayılır: 40 emoji (80 UTF-16 birimi) geçerli
    expect(nameProblem('😀'.repeat(NAME_MAX))).toBeNull()
    expect(nameProblem('a\u0007b')).toBe('invalid')
    expect(nameProblem('a‮b')).toBe('invalid')
    expect(normalizeName('  Ağ  ')).toBe('Ağ')
    expect(normalizeName(5)).toBeNull()
  })
})

describe('splitDoc / composeDoc', () => {
  it('ek pano yokken çıktı bugünkü tek pano belgesiyle birebir aynı', () => {
    const main = { v: 1, widgets: [W('a')], range: '7d' }
    expect(composeDoc({ main })).toEqual({ v: 1, widgets: [W('a')], range: '7d' })
    expect(composeDoc({ main: null })).toBeNull()
  })
  it('ek panolar, ad, etkin ve known', () => {
    const doc = composeDoc({
      main: { v: 1, widgets: [W('a')] },
      mainName: 'Benim',
      extras: [{ id: 'd-1', name: 'Gece', body: { v: 1, widgets: [W('b')] } }],
      active: 'd-1',
      known: ['d-1', 'd-old', 'BAD ID'],
    })
    expect(doc).toEqual({
      v: 1, widgets: [W('a')], name: 'Benim', active: 'd-1',
      dashboards: [{ id: 'd-1', name: 'Gece', v: 1, widgets: [W('b')] }],
      known: ['d-1', 'd-old'],
    })
    const p = splitDoc(doc)
    expect(p.main).toEqual({ v: 1, widgets: [W('a')] })
    expect(p.mainName).toBe('Benim')
    expect(p.active).toBe('d-1')
    expect(p.extras).toEqual([{ id: 'd-1', name: 'Gece', body: { v: 1, widgets: [W('b')] } }])
    expect(knownIdsOf(doc)).toEqual(['d-1', 'd-old'])
  })
  it('varsayılan ilk pano + ek pano: ilk panonun gövdesi somutlaşır, widgets daima dizi (eski pod 400 vermesin)', () => {
    const extras = [{ id: 'd-1', name: 'X', body: { v: 1, widgets: [] } }]
    const doc = composeDoc({ main: null, extras, known: ['d-1'] })
    expect(Array.isArray(doc.widgets)).toBe(true)
    expect(doc.widgets.length).toBeGreaterThan(0)
    expect(splitDoc(doc).main).toEqual({ v: 1, widgets: doc.widgets })
    expect(boardsOf(doc).map((b) => b.id)).toEqual([MAIN_ID, 'd-1'])
    // İzleyicinin varsayılan düzeni verilirse o kullanılır (yetkiye göre süzülmüş liste)
    const viewer = { v: 1, widgets: [W('x', 'activity', 'sm')] }
    expect(composeDoc({ main: null, extras, known: ['d-1'], defaultMain: viewer }).widgets).toEqual(viewer.widgets)
    // Son ek pano silindi (known dolu, extras boş) ya da yalnız ad: yine widgets dizisi
    expect(Array.isArray(composeDoc({ main: null, extras: [], known: ['d-1'], defaultMain: viewer }).widgets)).toBe(true)
    const named = composeDoc({ main: null, mainName: 'Benim', defaultMain: viewer })
    expect(named.widgets).toEqual(viewer.widgets)
    expect(named.name).toBe('Benim')
    // Liste gönderilmiyorsa varsayılan düzen null kalır (sunucu belgeyi siler)
    expect(composeDoc({ main: null, defaultMain: viewer })).toBeNull()
    // Bozuk varsayılan gövde → tam varsayılan düzen, yine dizi
    expect(Array.isArray(composeDoc({ main: null, mainName: 'A', defaultMain: { v: 1 } }).widgets)).toBe(true)
  })
  it('bozuk / tekrar eden / takım önekli / main kimlikli ek pano düşer, en çok 7 ek', () => {
    const many = Array.from({ length: 12 }, (_, i) => ({ id: `d-${i}`, name: `P${i}`, widgets: [] }))
    const p = splitDoc({
      v: 1, widgets: [],
      dashboards: [
        { id: 'main', name: 'x', widgets: [] },
        { id: TEAM_PREFIX + '5', name: 'x', widgets: [] },
        { id: 'd-0', name: '', widgets: [] },
        { id: 'd-0', name: 'ok', widgets: 'x' },
        ...many,
        { id: 'd-0', name: 'tekrar', widgets: [] },
      ],
    })
    expect(p.extras.length).toBe(MAX_DASHBOARDS - 1)
    expect(new Set(p.extras.map((e) => e.id)).size).toBe(p.extras.length)
    expect(p.extras.some((e) => e.id === 'main' || e.id.startsWith(TEAM_PREFIX))).toBe(false)
  })
})

describe('boyut, kayıp, kimlik, ad, sıra', () => {
  it('docBytes known alanını saymaz, null panoyu atar', () => {
    const prefs = { favorites: ['x'], dashboard: { v: 1, widgets: [] } }
    const a = docBytes(prefs, { v: 1, widgets: [], known: ['d-1'.repeat(10)] })
    const b = docBytes(prefs, { v: 1, widgets: [] })
    expect(a).toBe(b)
    expect(docBytes(prefs, null)).toBe(JSON.stringify({ favorites: ['x'] }).length)
  })
  it('boardsLost: eski pod ek panoları ya da adı düşürdü', () => {
    const sent = { v: 1, widgets: [], dashboards: [{ id: 'd-1', name: 'x', v: 1, widgets: [] }] }
    expect(boardsLost(sent, { v: 1, widgets: [] })).toBe(true)
    expect(boardsLost(sent, sent)).toBe(false)
    expect(boardsLost(sent, null)).toBe(false)
    expect(boardsLost({ v: 1, widgets: [], name: 'Ana', dashboards: [] }, { v: 1, widgets: [] })).toBe(true)
  })
  it('newBoardId çakışmaz ve kurala uyar', () => {
    const id = newBoardId(['main'], 1000, () => 0.5)
    expect(id).toMatch(/^d-[a-z0-9]+$/)
    const taken = [id]
    expect(newBoardId(taken, 1000, () => 0.5)).not.toBe(id)
  })
  it('copyName 40 kod noktasına sığar ve tekrar eden adda sayı ekler', () => {
    expect(copyName('Gece', 'kopya', [])).toBe('Gece kopya')
    expect(copyName('Gece', 'kopya', ['gece KOPYA'])).toBe('Gece kopya 2')
    const long = copyName('x'.repeat(40), 'kopya', [])
    expect([...long].length).toBeLessThanOrEqual(NAME_MAX)
    expect(long.endsWith(' kopya')).toBe(true)
  })
  it('moveBoard sınırda aynı diziyi döndürür', () => {
    const ex = [{ id: 'a' }, { id: 'b' }]
    expect(moveBoard(ex, 'a', -1)).toBe(ex)
    expect(moveBoard(ex, 'b', 1)).toBe(ex)
    expect(moveBoard(ex, 'a', 1).map((e) => e.id)).toEqual(['b', 'a'])
  })
  it('resolveActive: ilk geçerli aday, yoksa main', () => {
    expect(resolveActive([null, 'x', 'd-1'], ['main', 'd-1'])).toBe('d-1')
    expect(resolveActive(['gone'], ['main'])).toBe(MAIN_ID)
  })
})

describe('tarayıcı depolama', () => {
  beforeEach(() => localStorage.clear())
  it('etkin sekme okunur / yazılır, bozuk değer yok sayılır', () => {
    expect(readStoredActive()).toBeNull()
    writeStoredActive('d-1')
    expect(readStoredActive()).toBe('d-1')
    localStorage.setItem(ACTIVE_KEY, 'BAD ID')
    expect(readStoredActive()).toBeNull()
    writeStoredActive(null)
    expect(localStorage.getItem(ACTIVE_KEY)).toBeNull()
  })
  it('TV seçimi', () => {
    expect(readTvBoards()).toEqual({ mode: 'current', ids: [] })
    writeTvBoards({ mode: 'rotate', ids: ['main', 'd-1'] })
    expect(readTvBoards()).toEqual({ mode: 'rotate', ids: ['main', 'd-1'] })
    localStorage.setItem(TV_BOARDS_KEY, '{bozuk')
    expect(readTvBoards()).toEqual({ mode: 'current', ids: [] })
  })
})

describe('TV pano sırası', () => {
  const boards = [{ id: 'main' }, { id: 'd-1' }, { id: 'team-3' }]
  it('varsayılan: yalnız açık pano', () => {
    expect(tvBoardSequence(boards, { mode: 'current', ids: [] }, 'd-1')).toEqual(['d-1'])
    expect(tvBoardSequence(boards, null, 'gone')).toEqual(['main'])
  })
  it('dönüş: seçim boşsa hepsi, seçiliyse onlar (pano sırasıyla), birden azsa açık pano', () => {
    expect(tvBoardSequence(boards, { mode: 'rotate', ids: [] }, 'main')).toEqual(['main', 'd-1', 'team-3'])
    expect(tvBoardSequence(boards, { mode: 'rotate', ids: ['team-3', 'main'] }, 'main')).toEqual(['main', 'team-3'])
    expect(tvBoardSequence(boards, { mode: 'rotate', ids: ['team-3', 'gone'] }, 'd-1')).toEqual(['d-1'])
  })
  it('nextBoardId sona gelince başa döner', () => {
    expect(nextBoardId(['a', 'b'], 'a')).toBe('b')
    expect(nextBoardId(['a', 'b'], 'b')).toBe('a')
    expect(nextBoardId(['a', 'b'], 'x')).toBe('a')
    expect(nextBoardId([], 'x')).toBe('x')
  })
})

describe('dışa / içe aktarma', () => {
  const body = { v: 1, widgets: [W('a'), { id: 'n', type: 'note', size: 'sm', note: 'merhaba' }], range: '7d' }
  it('dışa aktarma {v:1, name, widgets} ve kişi verisi yok', () => {
    const ex = exportBoard('Gece', body)
    expect(ex.v).toBe(1)
    expect(ex.name).toBe('Gece')
    expect(ex.widgets.map((w) => w.id)).toEqual(['a', 'n'])
    expect(ex.range).toBe('7d')
    expect(JSON.stringify(ex)).not.toMatch(/user_id|owner|email/)
  })
  it('dosya adı Türkçe harfleri sadeleştirir', () => {
    expect(exportFileName('Çalışma Panosu', new Date(2026, 11, 25))).toBe('panom-calisma-panosu-20261225.json')
    expect(exportFileName('', new Date(2026, 0, 2))).toBe('panom-pano-20260102.json')
  })
  it('içe aktarma: geçerli dosya, bilinmeyen tür sayılır, kapsam takımları toplanır', () => {
    const text = JSON.stringify({
      v: 1, name: ' Takımım ',
      widgets: [W('a'), { id: 'z', type: 'future_widget', size: 'md' }, { id: 's', type: 'alerts_open', size: 'md', scope: { team_ids: [7, 9] } }],
    })
    const r = parseImport(text, (t) => t !== 'future_widget')
    expect(r.ok).toBe(true)
    expect(r.board.name).toBe('Takımım')
    expect(r.board.body.widgets.map((w) => w.id)).toEqual(['a', 'z', 's'])
    expect(r.unknownTypes).toBe(1)
    expect(r.teamIds).toEqual([7, 9])
  })
  it('içe aktarma KATI', () => {
    const code = (v) => parseImport(typeof v === 'string' ? v : JSON.stringify(v)).code
    expect(code('')).toBe('empty')
    expect(code('{x')).toBe('json')
    expect(code([1])).toBe('shape')
    expect(code({ v: 2, name: 'a', widgets: [] })).toBe('version')
    expect(code({ v: 1, name: '', widgets: [] })).toBe('name')
    expect(code({ v: 1, name: 'a' })).toBe('shape')
    expect(code({ v: 1, name: 'a', widgets: Array.from({ length: 25 }, (_, i) => W(`w${i}`)) })).toBe('tooMany')
    expect(code({ v: 1, name: 'a', widgets: [{ id: 'A B', type: 'x', size: 'md' }] })).toBe('widget')
    expect(code({ v: 1, name: 'a', widgets: [W('a'), W('a', 'note')] })).toBe('duplicate')
    expect(code('x'.repeat(IMPORT_MAX_BYTES + 1))).toBe('tooLarge')
  })
  it('paylaşım bağlantısı gidiş-dönüş; büyük pano bağlantıya sığmaz', () => {
    const ex = exportBoard('Küçük', { v: 1, widgets: [W('a')] })
    const sv = shareValue(ex)
    expect(sv.ok).toBe(true)
    expect(sv.value).toMatch(/^[A-Za-z0-9_-]+$/)
    expect(shareUrl(sv.value, 'https://sm.local')).toBe(`https://sm.local/?tab=mydash&md_import=${sv.value}`)
    const back = parseShareValue(sv.value)
    expect(back.ok).toBe(true)
    expect(back.board.name).toBe('Küçük')
    const big = exportBoard('Büyük', { v: 1, widgets: [{ id: 'n1', type: 'note', size: 'sm', note: 'ş'.repeat(1000) }] })
    expect(shareValue(big)).toMatchObject({ ok: false, code: 'tooLarge' })
    expect(parseShareValue('%%%').code).toBe('link')
    expect(parseShareValue('').code).toBe('link')
  })
})

describe('geri al / yinele', () => {
  it('pano başına yığın, en çok 20, yinele yığını yeni değişiklikte temizlenir', () => {
    let s = EMPTY_UNDO
    for (let i = 0; i < 25; i++) s = undoPush(s, 'main', { body: { n: i }, label: `L${i}` })
    expect(s.past.main.length).toBe(UNDO_MAX)
    expect(lastUndo(s, 'main').label).toBe('L24')
    expect(lastUndo(s, 'd-1')).toBeNull()
    const u = undoPop(s, 'main', { n: 'now' })
    expect(u.entry.body).toEqual({ n: 24 })
    expect(lastRedo(u.stacks, 'main')).toEqual({ body: { n: 'now' }, label: 'L24' })
    const r = redoPop(u.stacks, 'main', { n: 24 })
    expect(r.entry.body).toEqual({ n: 'now' })
    expect(lastUndo(r.stacks, 'main')).toEqual({ body: { n: 24 }, label: 'L24' })
    const again = undoPush(u.stacks, 'main', { body: { n: 'x' }, label: 'yeni' })
    expect(lastRedo(again, 'main')).toBeNull()
    expect(undoPop(EMPTY_UNDO, 'main', {})).toBeNull()
    expect(redoPop(EMPTY_UNDO, 'main', {})).toBeNull()
  })
  it('sameBoardsDoc known / active / alan sırasını yok sayar', () => {
    const a = { v: 1, widgets: [W('a')], dashboards: [{ id: 'd-1', name: 'x', v: 1, widgets: [] }], active: 'd-1', known: ['d-1'] }
    const b = { dashboards: [{ widgets: [], v: 1, name: 'x', id: 'd-1' }], widgets: [{ size: 'md', type: 'activity', id: 'a' }], v: 1 }
    expect(sameBoardsDoc(a, b)).toBe(true)
    expect(sameBoardsDoc(a, { ...b, widgets: [] })).toBe(false)
    expect(sameBoardsDoc(null, null)).toBe(true)
  })
})

describe('takım panosu satırı ve kapsam çipi', () => {
  it('teamBoardOf: geçerli satır → salt okunur pano, bozuk satır düşer', () => {
    const b = teamBoardOf({ team_id: 3, team_name: 'Ağ', name: 'Gece', version: 2, layout: { v: 1, widgets: [W('a')] }, published_by_name: 'Ayşe', published_at: '2026-12-25T08:00:00Z', can_manage: true })
    expect(b).toMatchObject({ id: TEAM_PREFIX + '3', kind: 'team', teamId: 3, teamName: 'Ağ', name: 'Gece', version: 2, publishedBy: 'Ayşe', canManage: true })
    expect(teamBoardOf({ team_id: 0, layout: { widgets: [] } })).toBeNull()
    expect(teamBoardOf({ team_id: 3, layout: null })).toBeNull()
    expect(teamBoardOf({ team_id: 3, team_name: '  ', layout: { widgets: [] } }).teamName).toBeNull()
  })
  it('görünmeyen takım "takım görünmüyor" çipi olur', () => {
    const t = (k, ...a) => `${k}|${a.join(',')}`
    const chips = scopeChipsOf({ team_ids: [1, 2] }, { t, teamNames: new Map([[1, 'Ağ'], [2, 'Veri']]), teamsState: 'ok', visibleIds: new Set([1]) })
    const hidden = chips.filter((c) => c.hidden)
    expect(hidden.length).toBe(1)
    expect(hidden[0].label).toContain('mydash.wscope.teamNotVisible')
  })
})

describe('personalContentOf — yayımlama / içe aktarma uyarıları (inceleme 2026-12-25)', () => {
  it('dolu not ve geçerli hızlı bağlantılar okunur; boş not ve bozuk bağlantı atlanır', () => {
    const body = { v: 1, widgets: [
      { id: 'n', type: 'note', size: 'md', note: 'Nöbet telefonu 0555 000 00 00' },
      { id: 'q', type: 'quick_links', size: 'md', links: [
        { label: 'Wiki', url: 'https://wiki.example.com/sayfa?gizli=1' },
        { label: 'Alarm geçmişi', tab: 'alerthistory' },
        { label: 'Yeni sürüm', tab: 'gelecek-sekme' },
        { label: '', url: 'https://bos.example.com' },
      ] },
    ] }
    const r = personalContentOf(body)
    expect(r.hasNote).toBe(true)
    expect(r.links).toEqual([
      { label: 'Wiki', kind: 'url', host: 'wiki.example.com' },
      { label: 'Alarm geçmişi', kind: 'tab', tab: 'alerthistory', known: true },
      { label: 'Yeni sürüm', kind: 'tab', tab: 'gelecek-sekme', known: false },
    ])
    expect(personalContentOf({ v: 1, widgets: [{ id: 'n', type: 'note', size: 'md', note: '   ' }] }))
      .toEqual({ hasNote: false, links: [] })
    expect(personalContentOf(null)).toEqual({ hasNote: false, links: [] })
  })
})
