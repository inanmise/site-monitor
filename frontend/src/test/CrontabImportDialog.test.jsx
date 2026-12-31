import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, fireEvent, waitFor } from './test-utils.jsx'

/**
 * H1 (2026-12-25): Nabız "crontab'dan içe aktar" penceresi — satırları oku (atlananlar nedeniyle), önizleme (dahil et /
 * ad / tekillik), ortak alan doğrulaması, MEVCUT oluşturma ucuyla TEK TEK oluşturma (`generate_key: true`, uzun formla
 * aynı 7/24 sorusu), Durdur (kalanlar "atlandı"), belirsiz cevap → koşu sonunda ada göre çözülür (körlemesine ikinci
 * istek yok), yalnız reddedilen / atlananlar yeniden denenir, sarılmış satırlar (yer tutucu / gerçek anahtar + uyarı),
 * indirme `downloadBlob` ile, kapatırken anahtar uyarısı.
 */
const toastMock = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), dismiss: vi.fn() }))
vi.mock('../components/ui/Toast.jsx', () => ({ useToast: () => toastMock, ToastProvider: ({ children }) => children }))

const noc = vi.hoisted(() => ({ ask: null, done: null }))
vi.mock('../components/noc/forms/useNocSaveConfirm.jsx', () => ({
  useNocSaveConfirm: () => ({ ask: (opts) => noc.ask(opts), dialog: null }),
}))

const download = vi.hoisted(() => ({ fn: null }))
vi.mock('../utils/csvExport.js', async (orig) => ({ ...(await orig()), downloadBlob: (...a) => download.fn(...a) }))

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => s ?? '', formatDateOnly: (s) => s ?? '',
  api: withApiFallback({
    monitoring: {
      createHeartbeatMonitor: vi.fn(),
      getHeartbeatMonitors: vi.fn(),
      listGroups: vi.fn(() => Promise.resolve({ success: true, data: [] })),
      listTags: vi.fn(() => Promise.resolve({ success: true, data: [] })),
    },
  }),
}))
import { api } from '../api/client'
import CrontabImportDialog from '../components/heartbeat/quick/CrontabImportDialog.jsx'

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
const CRONTAB = [
  '# yedekler',
  'MAILTO=ops@example.com',
  '0 2 * * * /opt/scripts/backup.sh',
  '*/15 * * * * /usr/local/bin/sync-data',
  '@reboot /opt/x/start.sh',
  '',
].join('\n')
const keyOf = (id) => `hbk_crontabSecretKey_${id}`
const created = (id, name) => ({ success: true, data: { id, name, team_id: 4, ping_url: `/api/public/heartbeat/hb_${String(id).padStart(22, 'a')}`, active: true }, key: keyOf(id) })

const $ = (sel) => document.querySelector(sel)
const $$ = (sel) => Array.from(document.querySelectorAll(sel))
const row = (key) => $(`[data-slot="hbm-ct-row"][data-key="${key}"]`)
const statusOf = (key) => row(key)?.querySelector('[data-slot="hbm-ct-status"]')?.getAttribute('data-status') ?? null
const wrapped = () => $('[data-slot="hbm-ct-wrapped"] pre code')?.textContent ?? ''

function setup(props = {}) {
  const onClose = vi.fn()
  const onCreated = vi.fn()
  const utils = render(
    <CrontabImportDialog open onClose={onClose} initialForm={INITIAL_FORM} toPayload={toPayload}
      teamOptions={TEAMS} canPickTeam fixedTeamName={null} existingNames={['Mevcut iş']} onCreated={onCreated} {...props} />,
  )
  return { ...utils, onClose, onCreated }
}
function clickSlot(slot) {
  const el = $(`[data-slot="${slot}"]`)
  if (!el) throw new Error(`yok: ${slot}`)
  fireEvent.click(el)
}
async function parse(text = CRONTAB) {
  fireEvent.change($('[data-slot="hbm-ct-text"]'), { target: { value: text } })
  clickSlot('hbm-ct-parse')
}
async function parsedRows(text = CRONTAB) {
  await parse(text)
  await waitFor(() => expect($$('[data-slot="hbm-ct-row"]').length).toBeGreaterThan(0))
}

beforeEach(() => {
  localStorage.setItem('site-monitor-lang', 'tr')
  vi.clearAllMocks()
  noc.done = vi.fn()
  noc.ask = vi.fn(async () => ({ nocNotify: false, asked: false, apply: (f) => f, done: noc.done }))
  download.fn = vi.fn(() => true)
  let next = 11
  api.monitoring.createHeartbeatMonitor.mockImplementation(async (body) => created(next++, body.name))
  api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [] })
})
afterEach(() => {
  localStorage.setItem('site-monitor-lang', 'en')
  vi.restoreAllMocks()
})

describe('crontab içe aktarma — okuma ve önizleme', () => {
  it('boş metinde "Satırları oku" kapalı; okununca işler tabloda, atlanan satır nedeniyle listelenir', async () => {
    setup()
    expect($('[data-slot="hbm-ct-parse"]').disabled).toBe(true)
    await parsedRows()
    expect($('[data-slot="hbm-ct-rows"]').getAttribute('data-layout')).toBe('table')
    expect($$('[data-slot="hbm-ct-row"]').map((r) => r.getAttribute('data-key'))).toEqual(['l3', 'l4'])
    expect(row('l3').querySelector('[data-slot="hbm-ct-name"]').value).toBe('backup.sh')
    expect(row('l4').querySelector('[data-slot="hbm-ct-name"]').value).toBe('sync-data')
    // Cron ifadesi + insan dilinde açıklama + komut satırda.
    expect(row('l4').textContent).toContain('*/15 * * * *')
    expect(row('l4').textContent).toContain('/usr/local/bin/sync-data')
    expect($$('[data-slot="hbm-ct-skipped"] li').map((li) => li.getAttribute('data-reason'))).toEqual(['REBOOT'])
    expect($('[data-slot="hbm-ct-summary"]').textContent).toBe('2 / 2 iş seçili · 1 satır atlandı')
    expect($('[data-slot="hbm-ct-run"]').textContent).toContain('Oluştur (2)')
    // Ortak alanlar: tek takım önseçili, grup ve etiket varsayılanı.
    expect($('[data-field="team_id"]').textContent).toContain('Takım A')
  })

  it('izlenecek satır yoksa uyarı verir; çok büyük içerik okunmaz', async () => {
    setup()
    await parse('@reboot /x.sh\n')
    await waitFor(() => expect($('[data-slot="hbm-ct-input-problem"]')?.textContent).toContain('İzleme oluşturulacak satır bulunamadı'))
    expect($$('[data-slot="hbm-ct-skipped"] li').map((li) => li.getAttribute('data-reason'))).toEqual(['REBOOT'])
    expect($('[data-slot="hbm-ct-run"]')).toBeNull()

    await parse(`0 2 * * * /x.sh ${'a'.repeat(70 * 1024)}\n`)
    await waitFor(() => expect($('[data-slot="hbm-ct-input-problem"]')?.textContent).toContain('64 KB'))
    expect($$('[data-slot="hbm-ct-row"]').length).toBe(0)
  })

  it('sistem biçiminde 6. alan kullanıcıdır; kullanıcısız / komutsuz satır nedeniyle atlanır', async () => {
    setup()
    fireEvent.click($('[data-slot="hbm-ct-system"]'))
    await parsedRows('0 2 * * * root /opt/x/backup.sh\n0 3 * * *\n0 4 * * * root\n')
    expect(row('l1').textContent).toContain('Satır 1 · root')
    expect($$('[data-slot="hbm-ct-skipped"] li').map((li) => li.getAttribute('data-reason'))).toEqual(['NO_USER', 'NO_COMMAND'])
  })

  it('ad önerisi sayfadaki adlarla ve diğer satırlarla tekil; satır uyarıları gösterilir', async () => {
    setup({ existingNames: ['backup.sh'] })
    await parsedRows('0 2 * * * /opt/a/backup.sh\n0 3 * * * /opt/b/backup.sh\n0 2 1 * 1 /opt/x/job.sh\n0 5 * * * /opt/x/run.sh &\n')
    expect(row('l1').querySelector('[data-slot="hbm-ct-name"]').value).toBe('backup.sh (2)')
    expect(row('l2').querySelector('[data-slot="hbm-ct-name"]').value).toBe('backup.sh (3)')
    expect(row('l3').querySelector('[data-warn="DOM_DOW_AND"]')).not.toBeNull()
    expect(row('l4').querySelector('[data-warn="NO_WRAP_BACKGROUND"]')).not.toBeNull()
  })

  it('CRON_TZ farklıysa saat dilimi bandı dilimi adıyla gösterilir; atlanan ortam satırları sayılır; boru hattı uyarısı', async () => {
    setup()
    await parsedRows('MAILTO=ops@example.com\nCRON_TZ=America/New_York\n0 2 * * * /opt/x/backup.sh | logger -t b\n')
    expect($('[data-slot="hbm-ct-tz-warn"]')?.textContent).toContain('America/New_York')
    expect($('[data-slot="hbm-ct-env-skipped"]')?.textContent).toBe('Ortam satırları (AD=değer) atlandı: 2 — bunlar için izleme oluşturulmaz.')
    expect(row('l3').querySelector('[data-warn="TZ_DIFFERS"]')).not.toBeNull()
    expect(row('l3').querySelector('[data-warn="WRAP_PIPELINE"]')).not.toBeNull()
  })

  it('İstanbul saat dilimi ya da dilimsiz crontab bant göstermez; ortam satırı yoksa özet yok', async () => {
    setup()
    await parsedRows('CRON_TZ=Europe/Istanbul\n0 2 * * * /opt/x/backup.sh\n')
    expect($('[data-slot="hbm-ct-tz-warn"]')).toBeNull()
    expect($('[data-slot="hbm-ct-env-skipped"]')?.textContent).toContain('1')
    expect(row('l2').querySelector('[data-warn="TZ_DIFFERS"]')).toBeNull()

    await parse('0 2 * * * /opt/x/backup.sh\n')
    await waitFor(() => expect($('[data-slot="hbm-ct-env-skipped"]')).toBeNull())
    expect(row('l1')).not.toBeNull()
  })
})

describe('crontab içe aktarma — doğrulama', () => {
  it('listede aynı ada çevrilen satır oluşturulmaz; hata satırın altında, istek gitmez', async () => {
    setup()
    await parsedRows()
    fireEvent.change(row('l4').querySelector('[data-slot="hbm-ct-name"]'), { target: { value: 'BACKUP.sh' } })
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(row('l4').textContent).toContain('Bu ad listede başka bir satırda da var.'))
    expect($('[data-slot="hbm-ct-problems"]')).not.toBeNull()
    expect(api.monitoring.createHeartbeatMonitor).not.toHaveBeenCalled()
    expect(noc.ask).not.toHaveBeenCalled()
  })

  it('takım seçilmeden oluşturulmaz (birden çok takım varken önseçim yok)', async () => {
    setup({ teamOptions: [{ value: '4', label: 'Takım A' }, { value: '5', label: 'Takım B' }] })
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect($('[data-field="team_id"]')?.textContent).toContain('Takım seçimi zorunludur'))
    expect(api.monitoring.createHeartbeatMonitor).not.toHaveBeenCalled()
  })

  it('tolerans aralık dışındaysa satırda hata gösterilir', async () => {
    setup()
    await parsedRows()
    fireEvent.change(row('l3').querySelector('[data-slot="hbm-ct-grace"]'), { target: { value: '0' } })
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(row('l3').querySelector('[data-slot="hbm-ct-grace"]').getAttribute('aria-invalid')).toBe('true'))
    expect(api.monitoring.createHeartbeatMonitor).not.toHaveBeenCalled()
  })
})

describe('crontab içe aktarma — oluşturma koşusu', () => {
  it('seçili satırları tek tek oluşturur; sarılmış satırlarda yer tutucu, gerçek anahtar yalnız seçenekle', async () => {
    const { onCreated } = setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l4')).toBe('done'))
    expect(statusOf('l3')).toBe('done')
    expect(noc.ask).toHaveBeenCalledTimes(1)
    expect(noc.ask.mock.calls[0][0]).toMatchObject({ type: 'HEARTBEAT', monitorId: null, locked: false })
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(2)
    const [b1] = api.monitoring.createHeartbeatMonitor.mock.calls[0]
    expect(b1).toMatchObject({
      name: 'backup.sh', team_id: 4, group_name: 'Zamanlanmış işler', tags: 'nabiz',
      schedule_mode: 'CRON', cron_expression: '0 2 * * *', generate_key: true,
    })
    expect(b1.grace_seconds).toBe(Number(row('l3').querySelector('[data-slot="hbm-ct-grace"]').value) * 60)
    expect(noc.done.mock.calls.map((c) => c[0])).toEqual([11, 12])
    expect(onCreated).toHaveBeenCalledTimes(1)

    const origin = window.location.origin
    let out = wrapped()
    expect(out).toContain('# HB_KEY_BACKUP_SH=<anahtarı buraya yazın>')
    expect(out).toContain('# HB_KEY_SYNC_DATA=<anahtarı buraya yazın>')
    expect(out).toContain('0 2 * * * /opt/scripts/backup.sh; rc=$?; curl')
    expect(out).toContain('"X-Heartbeat-Key: $HB_KEY_BACKUP_SH"')
    expect(out).toContain(`"${origin}/api/public/heartbeat/hb_${'11'.padStart(22, 'a')}$([ "$rc" -eq 0 ] || echo /fail)"`)
    expect(out).not.toContain(keyOf(11))
    expect($('[data-slot="hbm-ct-missing-keys"]')).toBeNull()

    fireEvent.click($('[data-slot="hbm-ct-include-keys"]'))
    await waitFor(() => expect(wrapped()).toContain(`HB_KEY_BACKUP_SH=${keyOf(11)}`))
    out = wrapped()
    expect(out).toContain(`HB_KEY_SYNC_DATA=${keyOf(12)}`)
    expect($('[data-slot="hbm-ct-keys-warn"]')).not.toBeNull()
    // Anahtar yalnız ekranda: depoya yazılmaz.
    const stored = JSON.stringify({ ...localStorage }) + JSON.stringify({ ...sessionStorage })
    expect(stored).not.toContain(keyOf(11))
    expect(window.location.href).not.toContain(keyOf(11))
    // Oluşturulan satır kilitli (yeniden gönderilmez).
    expect(row('l3').querySelector('[data-slot="hbm-ct-include"]').disabled).toBe(true)
    expect(row('l3').querySelector('[data-slot="hbm-ct-name"]').disabled).toBe(true)
  })

  it('seçilmeyen satır oluşturulmaz; "Hiçbirini seçme" sonrası istek gitmez', async () => {
    setup()
    await parsedRows()
    fireEvent.click(row('l4').querySelector('[data-slot="hbm-ct-include"]'))
    await waitFor(() => expect(row('l4').getAttribute('data-include')).toBe('false'))
    expect($('[data-slot="hbm-ct-run"]').textContent).toContain('Oluştur (1)')
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l3')).toBe('done'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(1)
    expect(statusOf('l4')).toBeNull()
  })

  it('hiçbir satır seçili değilse bilgi verir, istek gitmez', async () => {
    setup()
    await parsedRows()
    clickSlot('hbm-ct-none')
    await waitFor(() => expect($$('[data-slot="hbm-ct-row"][data-include="true"]').length).toBe(0))
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(toastMock.info).toHaveBeenCalled())
    expect(api.monitoring.createHeartbeatMonitor).not.toHaveBeenCalled()
  })

  it('7/24 sorusu iptal edilirse hiçbir istek gitmez', async () => {
    noc.ask = vi.fn(async () => null)
    setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(noc.ask).toHaveBeenCalled())
    await waitFor(() => expect($('[data-slot="hbm-ct-run"]').disabled).toBe(false))
    expect(api.monitoring.createHeartbeatMonitor).not.toHaveBeenCalled()
    expect(statusOf('l3')).toBeNull()
  })

  it('reddedilen satır sunucu metniyle gösterilir; yalnız o yeniden denenir', async () => {
    api.monitoring.createHeartbeatMonitor
      .mockImplementationOnce(async (body) => created(11, body.name))
      .mockImplementationOnce(async () => ({ success: false, status: 409, code: 'DUPLICATE_RECORD', field: 'name', error: 'Bu adla bir izleme zaten var.' }))
    const { onCreated } = setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l4')).toBe('rejected'))
    expect(row('l4').textContent).toContain('Bu adla bir izleme zaten var.')
    expect(onCreated).toHaveBeenCalledTimes(1)
    const retry = $('[data-slot="hbm-ct-retry"]')
    expect(retry.textContent).toContain('(1)')
    // Reddedilen satırın adı düzenlenebilir; yeniden deneme yalnız onu gönderir.
    fireEvent.change(row('l4').querySelector('[data-slot="hbm-ct-name"]'), { target: { value: 'sync-data gece' } })
    api.monitoring.createHeartbeatMonitor.mockImplementation(async (body) => created(13, body.name))
    fireEvent.click($('[data-slot="hbm-ct-retry"]'))
    await waitFor(() => expect(statusOf('l4')).toBe('done'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(3)
    expect(api.monitoring.createHeartbeatMonitor.mock.calls[2][0].name).toBe('sync-data gece')
    expect(onCreated).toHaveBeenCalledTimes(2)
    expect($('[data-slot="hbm-ct-retry"]')).toBeNull()
  })

  it('Durdur sonrası kalan satırlar "atlandı"; yeniden deneme yalnız onları gönderir', async () => {
    let release
    api.monitoring.createHeartbeatMonitor.mockImplementationOnce((body) => new Promise((res) => { release = () => res(created(11, body.name)) }))
    setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l3')).toBe('running'))
    expect(statusOf('l4')).toBe('pending')
    clickSlot('hbm-ct-stop')
    release()
    await waitFor(() => expect(statusOf('l4')).toBe('skipped'))
    expect(statusOf('l3')).toBe('done')
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(1)
    expect($('[data-slot="hbm-ct-stop"]')).toBeNull()
    fireEvent.click($('[data-slot="hbm-ct-retry"]'))
    await waitFor(() => expect(statusOf('l4')).toBe('done'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(2)
    expect(api.monitoring.createHeartbeatMonitor.mock.calls[1][0].name).toBe('sync-data')
  })
})

describe('crontab içe aktarma — belirsiz cevap', () => {
  it('yanıt alınamayan satır koşu sonunda ada göre bulunur: oluşturuldu sayılır, anahtarı yok', async () => {
    api.monitoring.createHeartbeatMonitor
      .mockImplementationOnce(async (body) => created(11, body.name))
      .mockImplementationOnce(async () => ({ success: false, status: 504 }))
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [
      { id: 12, name: 'SYNC-DATA', team_id: 4, ping_url: '/api/public/heartbeat/hb_bbbbbbbbbbbbbbbbbbbbbb' },
    ] })
    const { onCreated } = setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l4')).toBe('done'))
    expect(row('l4').textContent).toContain('anahtarı bu ekranda gösterilemiyor')
    // Belirsiz satır için ikinci oluşturma isteği GİTMEZ.
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(2)
    expect(onCreated).toHaveBeenCalledTimes(1)
    expect($('[data-slot="hbm-ct-missing-keys"]')).not.toBeNull()
    fireEvent.click($('[data-slot="hbm-ct-include-keys"]'))
    await waitFor(() => expect(wrapped()).toContain(`HB_KEY_BACKUP_SH=${keyOf(11)}`))
    expect(wrapped()).toContain('# HB_KEY_SYNC_DATA=<anahtarı buraya yazın>')
  })

  it('bulunamayan belirsiz satır reddedildi sayılır (yeniden denenebilir); başka takımdaki aynı ad "alınmış"', async () => {
    api.monitoring.createHeartbeatMonitor.mockImplementation(async () => ({ success: false, code: 'NETWORK_ERROR', status: 0 }))
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [{ id: 30, name: 'backup.sh', team_id: 5 }] })
    setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l4')).toBe('rejected'))
    expect(row('l4').textContent).toContain('bu adla izleme bulunamadı')
    expect(statusOf('l3')).toBe('rejected')
    expect(row('l3').textContent).toContain('Bu adla başka bir izleme var.')
    expect($('[data-slot="hbm-ct-retry"]').textContent).toContain('(2)')
  })

  it('liste okunamazsa satır "sonuç bilinmiyor" kalır, yeniden gönderilmez; "Yeniden denetle" ada göre çözer', async () => {
    api.monitoring.createHeartbeatMonitor
      .mockImplementationOnce(async (body) => created(11, body.name))
      .mockImplementationOnce(async () => ({ success: false, status: 502 }))
    api.monitoring.getHeartbeatMonitors.mockResolvedValueOnce({ success: false, status: 500 })
    const { onCreated } = setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(row('l4').textContent).toContain('izleme listesi okunamadı'))
    expect(statusOf('l4')).toBe('unknown')
    expect($('[data-slot="hbm-ct-retry"]')).toBeNull()
    // Bilinmeyen satır kilitli: "Oluştur" onu yeniden göndermez.
    expect($('[data-slot="hbm-ct-run"]').textContent).toContain('Oluştur (0)')
    expect(row('l4').querySelector('[data-slot="hbm-ct-include"]').disabled).toBe(true)
    expect(onCreated).toHaveBeenCalledTimes(1)

    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [{ id: 12, name: 'sync-data', team_id: 4 }] })
    clickSlot('hbm-ct-recheck')
    await waitFor(() => expect(statusOf('l4')).toBe('done'))
    expect(api.monitoring.createHeartbeatMonitor).toHaveBeenCalledTimes(2)
    expect(onCreated).toHaveBeenCalledTimes(2)
  })
})

describe('crontab içe aktarma — sonuç ve kapatma', () => {
  it('indirme downloadBlob ile; indirme başlamazsa hata bildirimi', async () => {
    setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect($('[data-slot="hbm-ct-download"]')).not.toBeNull())
    clickSlot('hbm-ct-download')
    expect(download.fn).toHaveBeenCalledTimes(1)
    const [name, blob] = download.fn.mock.calls[0]
    expect(name).toBe('crontab-nabiz.txt')
    expect(blob).toBeInstanceOf(Blob)
    expect(await blob.text()).toBe(wrapped())
    expect(toastMock.error).not.toHaveBeenCalled()

    download.fn = vi.fn(() => false)
    clickSlot('hbm-ct-download')
    expect(toastMock.error).toHaveBeenCalledTimes(1)
  })

  it('okunmamış pencere doğrudan kapanır; okunmuş ama oluşturulmamış satırlarda onay sorulur', async () => {
    const first = setup()
    fireEvent.click(document.querySelector('[aria-label="Kapat"]'))
    await waitFor(() => expect(first.onClose).toHaveBeenCalledTimes(1))
    first.unmount()

    const second = setup()
    await parsedRows()
    fireEvent.click(document.querySelector('[aria-label="Kapat"]'))
    await waitFor(() => expect(document.body.textContent).toContain('Kaydedilmemiş değişiklikler'))
    expect(second.onClose).not.toHaveBeenCalled()
  })

  it('oluşturulan anahtarlar varken kapatırken anahtar uyarısı sorulur', async () => {
    const { onClose } = setup()
    await parsedRows()
    clickSlot('hbm-ct-run')
    await waitFor(() => expect(statusOf('l4')).toBe('done'))
    fireEvent.click(document.querySelector('[aria-label="Kapat"]'))
    await waitFor(() => expect(document.body.textContent).toContain('Anahtarlar kaybolacak'))
    expect(onClose).not.toHaveBeenCalled()
  })
})
