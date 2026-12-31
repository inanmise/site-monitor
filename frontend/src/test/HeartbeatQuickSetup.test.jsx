import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * H1 (2026-12-25): Nabız "Hızlı kur" sihirbazı — adım göstergesi hata sayar, adımlar kendi doğrulamasıyla ilerler,
 * oluşturma MEVCUT uç + `generate_key: true` + uzun formla aynı 7/24 sorusu, sunucu alan hatası ilgili adıma döner,
 * belirsiz cevapta liste ada göre yeniden okunur (körlemesine ikinci istek yok), anahtar yalnız ekranda (depoda değil),
 * "İlk sinyal bekleniyor" paneli geçmişi yoklar (bulundu / zaman aşımı / izleme yok / okunamadı), "Gelişmiş görünüm"
 * değerleri uzun forma taşır.
 */
const toastMock = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), dismiss: vi.fn() }))
vi.mock('../components/ui/Toast.jsx', () => ({ useToast: () => toastMock, ToastProvider: ({ children }) => children }))

const noc = vi.hoisted(() => ({ ask: null, done: null, answer: 'yes' }))
vi.mock('../components/noc/forms/useNocSaveConfirm.jsx', () => ({
  useNocSaveConfirm: () => ({
    ask: (opts) => noc.ask(opts),
    dialog: null,
  }),
}))

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => s ?? '', formatDateOnly: (s) => s ?? '',
  api: withApiFallback({
    monitoring: {
      createHeartbeatMonitor: vi.fn(),
      getHeartbeatMonitors: vi.fn(),
      getHeartbeatHistory: vi.fn(),
      listGroups: vi.fn(() => Promise.resolve({ success: true, data: [{ name: 'Gece işleri' }] })),
      listTags: vi.fn(() => Promise.resolve({ success: true, data: [] })),
    },
  }),
}))
import { api } from '../api/client'
import HeartbeatQuickSetup from '../components/heartbeat/quick/HeartbeatQuickSetup.jsx'

const KEY = 'hbk_quickSetupSecretValue_123'
const INITIAL_FORM = {
  name: '', teamId: '', groupName: '', tags: '', active: true,
  schedule: { schedule_mode: 'INTERVAL', interval_seconds: 3600, cron_expression: '', windows: [], blackouts: [], skip_holidays: false, skip_dates: [] },
  graceSeconds: 300, graceCustom: false, nocNotify: false, nocGroupIds: [],
}
const toPayload = (form) => ({
  name: form.name,
  team_id: form.teamId ? Number(form.teamId) : null,
  group_name: form.groupName,
  tags: form.tags,
  schedule_mode: form.schedule.schedule_mode,
  interval_seconds: form.schedule.interval_seconds,
  cron_expression: form.schedule.cron_expression || null,
  grace_seconds: form.graceSeconds,
  noc_notify: !!form.nocNotify,
})
const TEAMS = [{ value: '4', label: 'Takım A' }]
const CREATED = { id: 9, name: 'Yedekleme', team_id: 4, ping_url: '/api/public/heartbeat/hb_abcdefghijklmnopqrstuv', active: true }

const $ = (sel) => document.querySelector(sel)
const $$ = (sel) => Array.from(document.querySelectorAll(sel))
const stepOf = () => $('[data-slot="hbm-quick-setup"]')?.getAttribute('data-step')

function setup(props = {}, opts = {}) {
  const onClose = vi.fn()
  const onCreated = vi.fn()
  const onAdvanced = vi.fn()
  const onOpenMonitor = vi.fn()
  const utils = render(
    <HeartbeatQuickSetup open onClose={onClose} initialForm={INITIAL_FORM} toPayload={toPayload}
      teamOptions={TEAMS} canPickTeam fixedTeamName={null} existingNames={['Mevcut iş']}
      onCreated={onCreated} onAdvanced={onAdvanced} onOpenMonitor={onOpenMonitor} {...props} />,
    opts,
  )
  return { ...utils, onClose, onCreated, onAdvanced, onOpenMonitor }
}

function typeName(value) {
  fireEvent.change($('[data-slot="hbm-qs-name"]'), { target: { value } })
}
function clickSlot(slot) {
  const el = $(`[data-slot="${slot}"]`)
  if (!el) throw new Error(`yok: ${slot}`)
  fireEvent.click(el)
}
function pickPreset(p) {
  const radio = $(`[data-preset="${p}"] [role="radio"]`)
  if (!radio) throw new Error(`hazır seçenek yok: ${p}`)
  fireEvent.click(radio)
}
async function toCreateStep(name = 'Yedekleme', preset = 'every5') {
  typeName(name)
  clickSlot('hbm-qs-next')
  await waitFor(() => expect(stepOf()).toBe('schedule'))
  pickPreset(preset)
  clickSlot('hbm-qs-next')
  await waitFor(() => expect(stepOf()).toBe('create'))
}

let visibility = 'visible'
beforeEach(() => {
  localStorage.setItem('site-monitor-lang', 'tr')
  vi.clearAllMocks()
  noc.done = vi.fn()
  noc.ask = vi.fn(async () => ({ nocNotify: false, asked: false, apply: (f) => f, done: noc.done }))
  api.monitoring.createHeartbeatMonitor.mockResolvedValue({ success: true, data: { ...CREATED }, key: KEY })
  api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [] })
  api.monitoring.getHeartbeatHistory.mockResolvedValue({ success: true, data: { items: [] } })
  visibility = 'visible'
  Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => visibility })
})
afterEach(() => {
  localStorage.setItem('site-monitor-lang', 'en')
  vi.restoreAllMocks()
  delete document.visibilityState
})

describe('Hızlı kur — adımlar ve doğrulama', () => {
  it('boş adla ilerlemez, adım göstergesi hatayı sayar; ad yazılınca hata kalkar ve zamanlama adımına geçer', async () => {
    setup()
    expect(stepOf()).toBe('basics')
    clickSlot('hbm-qs-next')
    await waitFor(() => expect($('[data-slot="hbm-qs-steps"] li[data-step="basics"] button')?.getAttribute('data-errors')).toBe('1'))
    expect(stepOf()).toBe('basics')
    expect($('[data-field="name"]')?.textContent).toBeTruthy()

    typeName('Yedekleme')
    await waitFor(() => expect($('[data-slot="hbm-qs-steps"] li[data-step="basics"] button')?.hasAttribute('data-errors')).toBe(false))
    clickSlot('hbm-qs-next')
    await waitFor(() => expect(stepOf()).toBe('schedule'))
    // Henüz ulaşılmayan adımlar kapalı, geçilen adım "done".
    expect($('[data-slot="hbm-qs-steps"] li[data-step="basics"]').getAttribute('data-state')).toBe('done')
    expect($('[data-slot="hbm-qs-steps"] li[data-step="key"] button').disabled).toBe(true)
  })

  it('sayfada görülen bir adla ilerlemez (ön denetim; karar sunucunun)', async () => {
    setup()
    typeName('  mevcut İŞ  '.replace('İŞ', 'iş'))
    clickSlot('hbm-qs-next')
    await waitFor(() => expect($('[data-slot="hbm-qs-steps"] li[data-step="basics"] button')?.getAttribute('data-errors')).toBe('1'))
    expect(stepOf()).toBe('basics')
  })

  it('hazır seçenek özetini ve toleransı günceller; geri dönünce değerler kaybolmaz', async () => {
    setup()
    typeName('Yedekleme')
    clickSlot('hbm-qs-next')
    await waitFor(() => expect(stepOf()).toBe('schedule'))
    const graceBefore = $('[data-slot="hbm-qs-grace"]').value
    pickPreset('every5')
    await waitFor(() => expect($('[data-slot="hbm-qs-grace"]').value).not.toBe(graceBefore))
    expect($('[data-slot="hbm-qs-schedule-text"]').textContent).not.toBe('—')

    pickPreset('weekly')
    await waitFor(() => expect($('[data-slot="hbm-qs-day"]')).toBeTruthy())
    expect($('[data-slot="hbm-qs-time"]')).toBeTruthy()

    pickPreset('cron')
    await waitFor(() => expect($('[data-slot="hbm-qs-cron"]')).toBeTruthy())
    clickSlot('hbm-qs-next')
    // Boş cron ifadesi → zamanlama adımında kalır, gösterge sayar.
    await waitFor(() => expect($('[data-slot="hbm-qs-steps"] li[data-step="schedule"] button')?.getAttribute('data-errors')).toBe('1'))
    expect(stepOf()).toBe('schedule')
    fireEvent.change($('[data-slot="hbm-qs-cron"]'), { target: { value: '0 3 * * 1-5' } })
    clickSlot('hbm-qs-next')
    await waitFor(() => expect(stepOf()).toBe('create'))

    clickSlot('hbm-qs-back')
    await waitFor(() => expect(stepOf()).toBe('schedule'))
    expect($('[data-slot="hbm-qs-cron"]').value).toBe('0 3 * * 1-5')
    clickSlot('hbm-qs-back')
    await waitFor(() => expect(stepOf()).toBe('basics'))
    expect($('[data-slot="hbm-qs-name"]').value).toBe('Yedekleme')
  })

  it('el ile değiştirilen tolerans hazır seçenek değişince korunur, "otomatik" düğmesi geri getirir', async () => {
    setup()
    typeName('Yedekleme')
    clickSlot('hbm-qs-next')
    await waitFor(() => expect(stepOf()).toBe('schedule'))
    fireEvent.change($('[data-slot="hbm-qs-grace"]'), { target: { value: '42' } })
    pickPreset('every5')
    await waitFor(() => expect($('[data-slot="hbm-qs-grace-auto"]')).toBeTruthy())
    expect($('[data-slot="hbm-qs-grace"]').value).toBe('42')
    clickSlot('hbm-qs-grace-auto')
    await waitFor(() => expect($('[data-slot="hbm-qs-grace"]').value).not.toBe('42'))
    expect($('[data-slot="hbm-qs-grace-auto"]')).toBeNull()
  })

  it('özet adımı ad, takım ve zamanlamayı gösterir', async () => {
    setup()
    await toCreateStep('Yedekleme', 'every15')
    const review = $('[data-slot="hbm-qs-review"]')
    expect(review.querySelector('[data-row="name"]').textContent).toContain('Yedekleme')
    expect(review.querySelector('[data-row="team"]').textContent).toContain('Takım A')
    expect(review.querySelector('[data-row="tags"]').textContent).toContain('nabiz')
    expect(review.querySelector('[data-row="schedule"]').textContent).not.toContain('—')
  })
})

describe('Hızlı kur — oluşturma', () => {
  it('mevcut uca generate_key ile gider, 7/24 sorusu sorulur, anahtar yalnız ekranda (depoda değil)', async () => {
    const { onCreated } = setup()
    await toCreateStep('Yedekleme', 'every5')
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(stepOf()).toBe('key'))

    expect(noc.ask).toHaveBeenCalledTimes(1)
    expect(noc.ask.mock.calls[0][0]).toMatchObject({ type: 'HEARTBEAT', monitorId: null, locked: false })
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(1)
    const body = api.monitoring.createHeartbeatMonitor.mock.calls[0][0]
    expect(body).toMatchObject({ name: 'Yedekleme', team_id: 4, generate_key: true, schedule_mode: 'INTERVAL', interval_seconds: 300, tags: 'nabiz' })
    expect(noc.done).toHaveBeenCalledWith(9)
    expect(onCreated).toHaveBeenCalledWith(expect.objectContaining({ id: 9 }))
    expect(onCreated.mock.calls[0][0]).not.toHaveProperty('key')

    expect($('[data-slot="hbm-qs-key-value"] code').textContent).toBe(KEY)
    expect($('[data-slot="hbm-qs-url"] code').textContent).toContain('/api/public/heartbeat/hb_abcdefghijklmnopqrstuv')
    // Anahtar hiçbir depoya yazılmaz.
    const dump = (s) => Array.from({ length: s.length }, (_, i) => `${s.key(i)}=${s.getItem(s.key(i))}`).join('\n')
    expect(dump(window.localStorage)).not.toContain(KEY)
    expect(dump(window.sessionStorage)).not.toContain(KEY)
    expect(window.location.href).not.toContain(KEY)
    // Oluşturduktan sonra geri adımlar kapalıdır; tekrar oluşturma yok.
    expect($('[data-slot="hbm-qs-steps"] li[data-step="basics"] button').disabled).toBe(true)
    expect($('[data-slot="hbm-qs-advanced"]')).toBeNull()
  })

  it('7/24 sorusunda vazgeçilirse istek gitmez', async () => {
    noc.ask = vi.fn(async () => null)
    setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(noc.ask).toHaveBeenCalled())
    await act(async () => {})
    expect(api.monitoring.createHeartbeatMonitor).not.toHaveBeenCalled()
    expect(stepOf()).toBe('create')
  })

  it('sunucu ad hatası ad adımına döner, alanın altında görünür', async () => {
    api.monitoring.createHeartbeatMonitor.mockResolvedValue({
      success: false, status: 409, code: 'DUPLICATE_RECORD', field: 'name', fields: { name: 'Bu ad başka bir takımda kullanılıyor.' },
      error: 'Bu ad başka bir takımda kullanılıyor.',
    })
    setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(stepOf()).toBe('basics'))
    expect($('[data-field="name"]').textContent).toContain('Bu ad başka bir takımda kullanılıyor.')
    expect($('[data-slot="hbm-qs-steps"] li[data-step="basics"] button').getAttribute('data-errors')).toBe('1')
  })

  it('sunucu cron hatası zamanlama adımına döner; tanınmayan alan bant olarak gösterilir', async () => {
    api.monitoring.createHeartbeatMonitor.mockResolvedValueOnce({
      success: false, status: 400, code: 'VALIDATION_FAILED', fields: { cron_expression: 'Geçersiz cron.' }, error: 'Geçersiz cron.',
    })
    setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(stepOf()).toBe('schedule'))
    expect($('[data-slot="hbm-qs-steps"] li[data-step="schedule"] button').getAttribute('data-errors')).toBe('1')

    api.monitoring.createHeartbeatMonitor.mockResolvedValueOnce({
      success: false, status: 400, code: 'VALIDATION_FAILED', fields: { min_runtime_seconds: 'Kısa çalışma alanı geçersiz.' }, error: 'x',
    })
    clickSlot('hbm-qs-next')
    await waitFor(() => expect(stepOf()).toBe('create'))
    clickSlot('hbm-qs-create')
    await waitFor(() => expect($('[data-slot="hbm-qs-banner"]')?.textContent).toContain('Kısa çalışma alanı geçersiz.'))
    expect(stepOf()).toBe('create')
  })

  it('belirsiz cevap (504): liste ada göre okunur, aynı takımda bulunursa oluşturulmuş sayılır (anahtar bilinmez)', async () => {
    api.monitoring.createHeartbeatMonitor.mockResolvedValue({ success: false, status: 504, code: 'REQUEST_TIMEOUT', error: 'zaman aşımı' })
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [{ ...CREATED, name: 'YEDEKLEME' }] })
    const { onCreated } = setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(stepOf()).toBe('key'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(1)
    expect(api.monitoring.getHeartbeatMonitors).toHaveBeenCalledTimes(1)
    expect($('[data-slot="hbm-qs-key-value"]')).toBeNull()
    expect($('[data-slot="hbm-qs-real-key"]')).toBeNull()
    expect(onCreated).toHaveBeenCalledWith(expect.objectContaining({ id: 9 }))
  })

  it('belirsiz cevap: bulunmazsa "yeniden oluştur" önerilir; ikinci istek ancak kullanıcı basınca gider', async () => {
    api.monitoring.createHeartbeatMonitor.mockResolvedValueOnce({ success: false, status: 0, code: 'NETWORK_ERROR' })
    setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect($('[data-slot="hbm-qs-unsure"]')?.getAttribute('data-state')).toBe('notFound'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(1)
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(stepOf()).toBe('key'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(2)
  })

  it('belirsiz cevap: ad başka takımdaysa "alınmış" der, oluşturulmuş saymaz', async () => {
    api.monitoring.createHeartbeatMonitor.mockResolvedValue({ success: false, status: 502 })
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [{ ...CREATED, team_id: 77 }] })
    const { onCreated } = setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect($('[data-slot="hbm-qs-unsure"]')?.getAttribute('data-state')).toBe('taken'))
    expect(onCreated).not.toHaveBeenCalled()
    expect(stepOf()).toBe('create')
  })

  it('belirsiz cevap: liste okunamazsa "yeniden denetle" — yalnız okuma tekrarlanır', async () => {
    api.monitoring.createHeartbeatMonitor.mockResolvedValue({ success: false, status: 504 })
    api.monitoring.getHeartbeatMonitors.mockResolvedValueOnce({ success: false, status: 500, error: 'x' })
    setup()
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect($('[data-slot="hbm-qs-unsure"]')?.getAttribute('data-state')).toBe('unreadable'))
    api.monitoring.getHeartbeatMonitors.mockResolvedValueOnce({ success: true, data: [{ ...CREATED }] })
    clickSlot('hbm-qs-recheck')
    await waitFor(() => expect(stepOf()).toBe('key'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(1)
    expect(api.monitoring.getHeartbeatMonitors).toHaveBeenCalledTimes(2)
  })

  it('"Gelişmiş görünüm" uzun formu sihirbaz değerleriyle verir', async () => {
    const { onAdvanced } = setup()
    typeName('Rapor işi')
    clickSlot('hbm-qs-next')
    await waitFor(() => expect(stepOf()).toBe('schedule'))
    pickPreset('every15')
    clickSlot('hbm-qs-advanced')
    expect(onAdvanced).toHaveBeenCalledTimes(1)
    const long = onAdvanced.mock.calls[0][0]
    expect(long).toMatchObject({ name: 'Rapor işi', teamId: '4', tags: 'nabiz', nocNotify: false })
    expect(long.schedule).toMatchObject({ schedule_mode: 'INTERVAL', interval_seconds: 900, windows: [], skip_holidays: false })
    expect(typeof long.graceSeconds).toBe('number')
  })

  it('takım seçilemiyorsa sabit takım adı gösterilir', () => {
    setup({ canPickTeam: false, fixedTeamName: 'Benim takımım', teamOptions: [{ value: '4', label: 'Benim takımım' }] })
    const input = $('[data-field="team_id"] input')
    expect(input.disabled).toBe(true)
    expect(input.value).toBe('Benim takımım')
  })

  it('değişiklik varken kapatmak onay ister; değişiklik yoksa doğrudan kapanır', async () => {
    const first = setup()
    const closeBtn = () => $$('button').find((b) => /kapat|close/i.test(b.getAttribute('aria-label') || ''))
    fireEvent.click(closeBtn())
    await waitFor(() => expect(first.onClose).toHaveBeenCalledTimes(1))
    first.unmount()

    const second = setup()
    typeName('Yarım iş')
    fireEvent.click(closeBtn())
    await waitFor(() => expect(document.body.textContent).toContain('Kaydedilmemiş değişiklikler'))
    expect(second.onClose).not.toHaveBeenCalled()
  })
})

describe('Hızlı kur — ilk sinyal bekleyişi', () => {
  async function toSignalStep(opts) {
    const utils = setup({}, opts)
    await toCreateStep()
    clickSlot('hbm-qs-create')
    await waitFor(() => expect(stepOf()).toBe('key'))
    clickSlot('hbm-qs-to-signal')
    await waitFor(() => expect(stepOf()).toBe('signal'))
    return utils
  }

  it('sinyal gelince türünü, zamanını, çalıştırma kimliğini ve iletisini gösterir', async () => {
    api.monitoring.getHeartbeatHistory.mockResolvedValue({
      success: true,
      data: { items: [{ id: 1, signal: 'SUCCESS', received_at: '2026-12-25T10:00:00Z', run_id: 'run-77', message: 'bitti', exit_code: 0 }] },
    })
    const { onOpenMonitor } = await toSignalStep()
    await waitFor(() => expect($('[data-slot="hbm-qs-signal"]').getAttribute('data-state')).toBe('found'))
    const detail = $('[data-slot="hbm-qs-signal-detail"]')
    expect(detail.getAttribute('data-signal')).toBe('SUCCESS')
    expect(detail.textContent).toContain('run-77')
    expect(detail.textContent).toContain('bitti')
    const call = api.monitoring.getHeartbeatHistory.mock.calls[0]
    expect(call[0]).toBe(9)
    expect(call[2]).toMatchObject({ timeoutMs: 20000 })
    expect(call[2].signal).toBeInstanceOf(AbortSignal)
    clickSlot('hbm-qs-open-monitor')
    expect(onOpenMonitor).toHaveBeenCalledWith(expect.objectContaining({ id: 9 }))
  })

  it('StrictMode altında da tek sonuçla biter', async () => {
    api.monitoring.getHeartbeatHistory.mockResolvedValue({ success: true, data: { items: [{ id: 2, signal: 'FAIL', received_at: '2026-12-25T10:00:00Z' }] } })
    await toSignalStep({ reactStrictMode: true })
    await waitFor(() => expect($('[data-slot="hbm-qs-signal"]').getAttribute('data-state')).toBe('found'))
    expect($('[data-slot="hbm-qs-signal-detail"]').getAttribute('data-signal')).toBe('FAIL')
  })

  it('okuma başarısızsa uyarır ve beklemeye devam eder; izleme silinmişse (404) durur', async () => {
    api.monitoring.getHeartbeatHistory.mockResolvedValueOnce({ success: false, status: 500, error: 'x' })
    await toSignalStep()
    await waitFor(() => expect($('[data-slot="hbm-qs-read-problem"]')).toBeTruthy())
    expect($('[data-slot="hbm-qs-signal"]').getAttribute('data-state')).toBe('waiting')
  })

  it('izleme artık yoksa (kodsuz 404) "yok" durumuna geçer', async () => {
    api.monitoring.getHeartbeatHistory.mockResolvedValue({ success: false, status: 404 })
    await toSignalStep()
    await waitFor(() => expect($('[data-slot="hbm-qs-signal"]').getAttribute('data-state')).toBe('gone'))
  })

  it('gizli sekmede yoklama durur; görünür olunca sürer ve 15 dk dolduysa zaman aşımına düşer', async () => {
    let clock = Date.UTC(2026, 11, 25, 9, 0, 0)
    vi.spyOn(Date, 'now').mockImplementation(() => clock)
    await toSignalStep()
    await waitFor(() => expect(api.monitoring.getHeartbeatHistory).toHaveBeenCalled())
    const callsBefore = api.monitoring.getHeartbeatHistory.mock.calls.length

    // Sekme gizlenir; ardından 16 dk geçmiş gibi görünür olur.
    visibility = 'hidden'
    clickSlot('hbm-qs-back-key')
    await waitFor(() => expect(stepOf()).toBe('key'))
    clickSlot('hbm-qs-to-signal')
    await waitFor(() => expect($('[data-slot="hbm-qs-signal"]')?.getAttribute('data-state')).toBe('paused'))
    expect(api.monitoring.getHeartbeatHistory.mock.calls.length).toBe(callsBefore)

    clock += 16 * 60_000
    visibility = 'visible'
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await waitFor(() => expect($('[data-slot="hbm-qs-signal"]').getAttribute('data-state')).toBe('timeout'))
    expect(api.monitoring.getHeartbeatHistory.mock.calls.length).toBe(callsBefore)
    expect($('[data-slot="hbm-qs-guide-trouble"]')).toBeTruthy()

    // "Yeniden bekle" yeni bir 15 dk bütçesi başlatır.
    clickSlot('hbm-qs-wait-again')
    await waitFor(() => expect(api.monitoring.getHeartbeatHistory.mock.calls.length).toBe(callsBefore + 1))
    expect($('[data-slot="hbm-qs-signal"]').getAttribute('data-state')).toBe('waiting')
  })

  it('pencere kapanınca süren okuma iptal edilir', async () => {
    let seen = null
    api.monitoring.getHeartbeatHistory.mockImplementation((_id, _p, opts) => {
      seen = opts.signal
      return new Promise(() => {})
    })
    const { unmount } = await toSignalStep()
    await waitFor(() => expect(seen).toBeTruthy())
    unmount()
    expect(seen.aborted).toBe(true)
  })
})
