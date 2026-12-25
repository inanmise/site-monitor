import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — izlemeye bağlı görev (N-B, 2026-12-25), gün sayfası tarafı:
 *  - bağlı izleme çipi (tür + ad) görünür izlemede uygulama içinde açılır; gizli / silinmiş / okunamayan izleme adıyla
 *    söylenir ve bağlantı olmaz;
 *  - "Şimdi kontrol et" yalnız sunucu `can_check: true` dediğinde ve satır yazılabilirken çizilir; tıklama mevcut kalite
 *    işlem yolundan `checkItemMonitor`'a gider (tarih / görev / dönem), dönen kanıt satıra yazılır (sağlıklı = ok tonu);
 *  - taze sonuç gelmezse (`pending`) bilgi iletisi, kanıt değişmez; sunucu reddi hata iletisi;
 *  - bilinmeyen kanıt durumu nötr tondadır (asla yeşil değil); dbquery kanıtında yalnız sayılar (satır verisi yok);
 *  - işaretleme anındaki sayaç değerleri: okunamayan "—" (asla 0 değil), gizli çizilmez, kısmi "≥ n";
 *  - otomatik tamamlanan görev "SiteMonitor (otomatik)" ile söylenir.
 */
const toastMock = vi.hoisted(() => ({
  success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn(), action: vi.fn(), dismiss: vi.fn(),
}))
vi.mock('../components/ui/Toast.jsx', () => ({
  useToast: () => toastMock,
  ToastProvider: ({ children }) => children,
}))
vi.mock('../components/oncallroutine/useRoutineBadge.js', () => ({
  refreshRoutineBadge: vi.fn(),
  useRoutineBadge: () => null,
  fetchRoutineMe: vi.fn(),
  badgeOf: () => null,
  resetRoutineBadgeForTests: () => {},
  ROUTINE_BADGE_POLL_MS: 60_000,
  ROUTINE_BADGE_KICK_MS: 800,
}))
vi.mock('../components/oncallroutine/ProblemsPanel.jsx', () => ({
  default: (p) => <div data-slot="stub-problems" data-total={String(p.total)} />,
}))
const navigateMock = vi.hoisted(() => vi.fn())
vi.mock('../utils/navigate.js', async (orig) => ({ ...(await orig()), navigateTo: navigateMock }))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  getRecentFailures: () => [],
  api: withApiFallback({
    oncallRoutines: {
      day: vi.fn(), signals: vi.fn(), setItemState: vi.fn(), bulkItemState: vi.fn(), saveItemNote: vi.fn(),
      events: vi.fn(), reopenDay: vi.fn(), completeDay: vi.fn(), template: vi.fn(), people: vi.fn(), assign: vi.fn(),
      clearAssignment: vi.fn(), saveDayNote: vi.fn(), saveHandoverNote: vi.fn(), ackHandover: vi.fn(), problems: vi.fn(),
      calendar: vi.fn(), assignTask: vi.fn(), saveShiftNote: vi.fn(), checkItemMonitor: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))

import { api } from '../api/client'
import DayView from '../components/oncallroutine/DayView.jsx'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { expectWraps } from './helpers/cardWrap.js'
import {
  KEY, ME, TEAM_ID, TEAM_NAME, TODAY,
  buildDaySheet, buildSignals, buildTemplateResponse, fail, ok, serverItem, withItem,
} from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const OR_FNS = ['day', 'signals', 'setItemState', 'bulkItemState', 'saveItemNote', 'events', 'reopenDay', 'completeDay',
  'template', 'people', 'assign', 'clearAssignment', 'saveDayNote', 'saveHandoverNote', 'ackHandover', 'problems',
  'calendar', 'assignTask', 'saveShiftNote', 'checkItemMonitor']
const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const row = (key) => document.querySelector(`[data-slot="or-task"][data-key="${key}"]`)
const inRow = (key, name) => row(key)?.querySelector(`[data-slot="${name}"]`) || null
const inRowAll = (key, name) => [...(row(key)?.querySelectorAll(`[data-slot="${name}"]`) || [])]

const LONG_MONITOR = 'İnternet Şubesi Giriş Sayfası (Kurumsal Müşteriler ve Bireysel Bankacılık Ortak Giriş Uç Noktası)'
const PING = Object.freeze({ type: 'ping', id: 41, name: LONG_MONITOR, active: true })

function renderDay(opts) {
  return render(
    <DayView teamId={TEAM_ID} teamName={TEAM_NAME} member canManage={false} date={null} pendingOnly={false}
      meName={ME.name} onPendingChange={vi.fn()} onDateChange={vi.fn()} onEditTemplate={vi.fn()} />,
    opts,
  )
}
const sheetWith = (patch) => withItem(buildDaySheet(), 't-errors', patch)
async function load(patch, opts) {
  or().day.mockImplementation(() => Promise.resolve(ok(sheetWith(patch))))
  renderDay(opts)
  await waitFor(() => expect(row(KEY.errors)).not.toBeNull())
}

beforeEach(() => {
  for (const n of OR_FNS) or()[n].mockReset()
  for (const f of Object.values(toastMock)) f.mockReset()
  navigateMock.mockReset()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  or().signals.mockImplementation(() => Promise.resolve(ok(buildSignals())))
  or().template.mockImplementation(() => Promise.resolve(ok(buildTemplateResponse())))
  or().events.mockImplementation(() => Promise.resolve(ok({ items: [], has_more: false })))
})
afterEach(() => vi.restoreAllMocks())

describe('izleme çipi', () => {
  it('görünür izleme: tür + tam ad (sarar), tıklama izleme sayfasını açar; bağ yoksa hiçbir şey çizilmez', async () => {
    await load({ monitor: PING, can_check: true })
    const box = inRow(KEY.errors, 'or-task-monitor')
    expect(box).not.toBeNull()
    expect(box.dataset.state).toBe('visible')
    expect(box.dataset.type).toBe('ping')
    const open = inRow(KEY.errors, 'or-task-monitor-open')
    expect(open.textContent).toContain(LONG_MONITOR)
    expect(open.textContent).toContain(TR['alh.mtype.ping'])
    expectWraps(open.querySelector('span'))
    fireEvent.click(open)
    expect(navigateMock).toHaveBeenCalledWith('ping', { monitor: '41' })
    // Bağsız görev
    expect(inRow(KEY.dash, 'or-task-monitor')).toBeNull()
  })

  it('gizli / silinmiş / okunamayan izleme adıyla söylenir, bağlantı yok', async () => {
    for (const [mon, key, state] of [
      [{ type: 'http', id: 9, hidden: true }, 'or.mon.hidden', 'hidden'],
      [{ type: 'http', id: 9, missing: true }, 'or.mon.missing', 'missing'],
      [{ type: 'http', id: 9, unavailable: true }, 'or.mon.unavailable', 'unavailable'],
    ]) {
      const { unmount } = render(<div />)
      unmount()
      or().day.mockImplementation(() => Promise.resolve(ok(sheetWith({ monitor: mon, can_check: false }))))
      const r = renderDay()
      await waitFor(() => expect(inRow(KEY.errors, 'or-task-monitor')).not.toBeNull())
      expect(inRow(KEY.errors, 'or-task-monitor').dataset.state).toBe(state)
      expect(inRow(KEY.errors, 'or-task-monitor-open')).toBeNull()
      expect(inRow(KEY.errors, 'or-task-monitor-text').textContent).toContain(tr(key, TR['alh.mtype.http']))
      expect(inRow(KEY.errors, 'or-task-monitor-check')).toBeNull()
      r.unmount()
    }
  })

  it('duraklatılmış izleme rozeti; otomatik tamamlama rozeti', async () => {
    await load({ monitor: { ...PING, active: false, auto_complete: true }, can_check: false })
    expect(inRow(KEY.errors, 'or-task-monitor').dataset.state).toBe('paused')
    expect(inRow(KEY.errors, 'or-task-monitor-paused').textContent).toBe(TR['or.mon.paused'])
    expect(inRow(KEY.errors, 'or-task-auto').textContent).toContain(TR['or.mon.auto'])
  })
})

describe('Şimdi kontrol et', () => {
  it('düğme yalnız can_check: true iken; tıklama checkItemMonitor → dönen kanıt satıra yazılır (sağlıklı = ok)', async () => {
    await load({ monitor: PING, can_check: true })
    const btn = inRow(KEY.errors, 'or-task-monitor-check')
    expect(btn).not.toBeNull()
    expect(btn.getAttribute('aria-label')).toBe(tr('or.mon.checkAria', `${TR['alh.mtype.ping']}: ${LONG_MONITOR}`))
    or().checkItemMonitor.mockResolvedValue(ok({
      changed: true,
      item: serverItem('t-errors', {
        monitor: PING, can_check: true,
        evidence: { monitor_type: 'ping', monitor_id: 41, checked_at: '2026-11-26T10:40:00Z', status: 'up',
          summary: 'Yanıt verdi (4/4 paket)', response_ms: 12, by_name: ME.name, at: '2026-11-26T10:40:05Z' },
      }),
    }))
    fireEvent.click(btn)
    await waitFor(() => expect(inRow(KEY.errors, 'or-task-evidence')).not.toBeNull())
    expect(or().checkItemMonitor).toHaveBeenCalledTimes(1)
    expect(or().checkItemMonitor).toHaveBeenCalledWith(TEAM_ID, {
      date: TODAY, task_id: 't-errors', period_kind: 'DAY', period_key: TODAY,
    })
    const ev = inRow(KEY.errors, 'or-task-evidence')
    expect(ev.dataset.status).toBe('up')
    expect(inRow(KEY.errors, 'or-task-evidence-status').dataset.tone).toBe('ok')
    expect(inRow(KEY.errors, 'or-task-evidence-status').textContent).toBe(TR['or.mon.status.up'])
    expect(ev.textContent).toContain(ME.name)
    expect(ev.textContent).toContain(tr('or.mon.bit.responseMs', 12))
    expect(inRow(KEY.errors, 'or-task-evidence-summary').textContent).toBe('Yanıt verdi (4/4 paket)')
    expect(toastMock.error).not.toHaveBeenCalled()
  })

  it('can_check: false ya da okuma kipindeki gün → düğme yok', async () => {
    await load({ monitor: PING, can_check: false })
    expect(inRow(KEY.errors, 'or-task-monitor')).not.toBeNull()
    expect(inRow(KEY.errors, 'or-task-monitor-check')).toBeNull()
  })

  it('taze sonuç yok (pending) → bilgi iletisi, kanıt değişmez', async () => {
    const old = { monitor_type: 'ping', monitor_id: 41, checked_at: '2026-11-26T08:00:00Z', status: 'down', summary: 'Yanıt yok' }
    await load({ monitor: PING, can_check: true, evidence: old })
    expect(inRow(KEY.errors, 'or-task-evidence').dataset.status).toBe('down')
    or().checkItemMonitor.mockResolvedValue(ok({
      changed: false, pending: 'queued', item: serverItem('t-errors', { monitor: PING, can_check: true, evidence: old }),
    }))
    fireEvent.click(inRow(KEY.errors, 'or-task-monitor-check'))
    await waitFor(() => expect(toastMock.info).toHaveBeenCalledWith(TR['or.mon.pending.queued'], 6000))
    expect(inRow(KEY.errors, 'or-task-evidence').dataset.status).toBe('down')
    expect(inRow(KEY.errors, 'or-task-evidence-status').dataset.tone).toBe('bad')
  })

  it('StrictMode (bağla → sök → bağla): kontrol bitince düğme yeniden kullanılabilir, ikinci tıklama ikinci istek', async () => {
    await load({ monitor: PING, can_check: true }, { reactStrictMode: true })
    const evidence = { monitor_type: 'ping', monitor_id: 41, checked_at: '2026-11-26T10:40:00Z', status: 'up' }
    or().checkItemMonitor.mockResolvedValue(ok({
      changed: true, item: serverItem('t-errors', { monitor: PING, can_check: true, evidence }),
    }))
    fireEvent.click(inRow(KEY.errors, 'or-task-monitor-check'))
    await waitFor(() => expect(inRow(KEY.errors, 'or-task-evidence')).not.toBeNull())
    await waitFor(() => expect(inRow(KEY.errors, 'or-task-monitor-check').disabled).toBe(false))
    fireEvent.click(inRow(KEY.errors, 'or-task-monitor-check'))
    await waitFor(() => expect(or().checkItemMonitor).toHaveBeenCalledTimes(2))
  })

  it('sunucu reddi (403 MONITOR_CHECK_NOT_ALLOWED) → sunucunun metni hata iletisinde; düğme yeniden kullanılabilir', async () => {
    await load({ monitor: PING, can_check: true })
    or().checkItemMonitor.mockResolvedValue(fail(403, 'MONITOR_CHECK_NOT_ALLOWED', { error: 'Bu izlemeyi kontrol etme yetkiniz yok.' }))
    fireEvent.click(inRow(KEY.errors, 'or-task-monitor-check'))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalled())
    expect(toastMock.error.mock.calls[0][0]).toBe('Bu izlemeyi kontrol etme yetkiniz yok.')
    expect(inRow(KEY.errors, 'or-task-evidence')).toBeNull()
    await waitFor(() => expect(inRow(KEY.errors, 'or-task-monitor-check').disabled).toBe(false))
  })
})

describe('kanıt gösterimi', () => {
  it('bilinmeyen / tanınmayan durum nötr (asla yeşil değil)', async () => {
    await load({ monitor: PING, can_check: true, evidence: { monitor_type: 'ping', monitor_id: 41, status: 'garip' } })
    expect(inRow(KEY.errors, 'or-task-evidence').dataset.status).toBe('unknown')
    expect(inRow(KEY.errors, 'or-task-evidence-status').dataset.tone).toBe('neutral')
    expect(inRow(KEY.errors, 'or-task-evidence-status').textContent).toBe(TR['or.mon.status.unknown'])
  })

  it('dbquery kanıtı yalnız sayılar: süre, satır sayısı (sınırda "en az"), geçen kural; satır verisi yok', async () => {
    await load({
      monitor: { type: 'dbquery', id: 7, name: 'Bekleyen havaleler', active: true }, can_check: true,
      evidence: { monitor_type: 'dbquery', monitor_id: 7, status: 'warn', duration_ms: 320, row_count: 500,
        row_count_capped: true, rules_passed: 1, rules_total: 2, summary: 'Kural ihlali: bekleyen sayısı' },
    })
    const bits = inRowAll(KEY.errors, 'or-task-evidence-bit').map((b) => b.textContent)
    expect(bits.join(' ')).toContain(tr('or.mon.bit.durationMs', 320))
    expect(bits.join(' ')).toContain(tr('or.mon.bit.rowsCapped', 500))
    expect(bits.join(' ')).toContain(tr('or.mon.bit.rules', 1, 2))
    expect(inRow(KEY.errors, 'or-task-evidence-status').dataset.tone).toBe('warn')
  })

  it('otomatik tamamlanan görev: kanıt "SiteMonitor (otomatik)"', async () => {
    await load({
      monitor: { ...PING, auto_complete: true }, can_check: true, state: 'DONE', state_by_name: 'SiteMonitor (otomatik)',
      state_at: '2026-11-26T07:10:00Z', version: 2,
      evidence: { monitor_type: 'ping', monitor_id: 41, status: 'up', auto: true, checked_at: '2026-11-26T07:09:00Z' },
    })
    const ev = inRow(KEY.errors, 'or-task-evidence')
    expect(ev.dataset.auto).toBe('true')
    expect(ev.textContent).toContain(TR['or.mon.byAuto'])
  })

  it('gizli kanıt ayrıntısı: parça ve özet çizilmez, "görme yetkiniz yok" denir', async () => {
    await load({
      monitor: { type: 'http', id: 9, hidden: true }, can_check: false,
      evidence: { monitor_type: 'http', monitor_id: 9, status: 'down', hidden: true, response_ms: 99, summary: 'gizli' },
    })
    expect(inRowAll(KEY.errors, 'or-task-evidence-bit')).toHaveLength(0)
    expect(inRow(KEY.errors, 'or-task-evidence-summary')).toBeNull()
    expect(inRow(KEY.errors, 'or-task-evidence').textContent).toContain(TR['or.mon.evidenceHidden'])
  })
})

describe('işaretleme anındaki sayaçlar', () => {
  it('yapılmış görevde: değer, kısmi "≥ n", okunamayan "—" (asla 0); gizli çizilmez', async () => {
    await load({
      state: 'DONE', state_by_name: ME.name, state_by_me: true, state_at: '2026-11-26T09:00:00Z', version: 2,
      signals_at_tick: [
        { key: 'open_alerts', value: 3 },
        { key: 'down_monitors', value: 2, partial: true },
        { key: 'stale_monitors', unknown: true },
        { key: 'open_incidents', hidden: true },
      ],
    })
    const box = inRow(KEY.errors, 'or-task-signals-at-tick')
    expect(box).not.toBeNull()
    expect(box.textContent).toContain(TR['or.mon.atTick'])
    const items = inRowAll(KEY.errors, 'or-task-signal-at-tick')
    expect(items.map((i) => i.dataset.key)).toEqual(['open_alerts', 'down_monitors', 'stale_monitors'])
    expect(items[0].textContent).toContain('3')
    expect(items[1].textContent).toContain('≥ 2')
    expect(items[2].dataset.unknown).toBe('true')
    expect(items[2].textContent).toContain('—')
    expect(items[2].textContent).not.toMatch(/\b0\b/)
  })

  it('bekleyen görevde sayaç satırı çizilmez', async () => {
    await load({ signals_at_tick: [{ key: 'open_alerts', value: 3 }] })
    expect(inRow(KEY.errors, 'or-task-signals-at-tick')).toBeNull()
    expect(screen.queryByText(TR['or.mon.atTick'])).toBeNull()
  })
})
