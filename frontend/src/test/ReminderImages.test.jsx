import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'

/**
 * Hatırlatma görselleri (ReminderImages, 2026-12-11). Pinlenenler:
 *  - görsel ekleme dosya seçiciyle: hazırlanır, yüklenir, liste `onChange` ile büyür;
 *  - hazırlama hatası çevrilmiş metinle gösterilir, yükleme yapılmaz;
 *  - sınır reddi kendi metniyle, yeniden denenmez; geçici ret (5xx) dosyayı tutar → "Yeniden dene" aynı dosyayı yollar;
 *  - silme onayla gider; reddedilirse sunucu metni; doluysa ekleme alanı yok; salt okunur görünümde düğme yok;
 *  - saf yardımcılar: `uploadFailureText`, `uploadRetryable`, `prepareForUpload`.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    reminders: {
      get: vi.fn(), uploadImage: vi.fn(), deleteImage: vi.fn(), imageUrl: (id) => `/api/reminders/images/${id}`,
    },
  }),
}))
vi.mock('../components/techerror/imagePrep.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, prepareImage: vi.fn() }
})

import { api } from '../api/client'
import { ImagePrepError, prepareImage } from '../components/techerror/imagePrep.js'
import ReminderImages, {
  prepareForUpload, uploadFailureText, uploadRetryable, pasteKey, storedImageName, findOwnUpload,
} from '../components/reminders/ReminderImages.jsx'

const IMG = (id) => ({ id, width: 800, height: 600, size_bytes: 1000 })
const rem = (images = []) => ({ id: 7, title: 'SSL sözleşmesi yenile', images })
const fileInput = () => document.querySelector('[data-slot="rm-image-input"]')
const pick = (name = 'a.png') => {
  const f = new File([new Uint8Array([137, 80, 78, 71])], name, { type: 'image/png' })
  fireEvent.change(fileInput(), { target: { files: [f] } })
  return f
}
const t = (k, ...p) => [k, ...p].join('|')

beforeEach(() => {
  vi.clearAllMocks()
  prepareImage.mockImplementation(async (file) => ({ file, info: {} }))
  api.reminders.get.mockReset()
  api.reminders.get.mockResolvedValue({ success: true, data: { id: 7, images: [] } })
})

describe('ReminderImages — bileşen', () => {
  it('salt okunur ve görselsiz → hiçbir şey çizmez', () => {
    const { container } = render(<ReminderImages reminder={rem()} editable={false} />)
    expect(container.querySelector('[data-slot="rm-images"]')).toBeNull()
  })

  it('salt okunur görselli → küçük resim var, sil / ekle yok', () => {
    render(<ReminderImages reminder={rem([IMG(1)])} editable={false} />)
    expect(document.querySelectorAll('[data-slot="rm-image"]')).toHaveLength(1)
    expect(document.querySelector('[data-slot="rm-image-delete"]')).toBeNull()
    expect(document.querySelector('[data-slot="rm-image-add"]')).toBeNull()
  })

  it('dosya seçilince hazırlanır, yüklenir ve liste büyür', async () => {
    const onChange = vi.fn()
    api.reminders.uploadImage.mockResolvedValue({ success: true, data: { image: IMG(9) } })
    render(<ReminderImages reminder={rem([IMG(1)])} editable onChange={onChange} />)
    expect(document.querySelector('[data-slot="rm-image-add"]')).toBeTruthy()
    pick()
    await waitFor(() => expect(onChange).toHaveBeenCalled())
    expect(prepareImage).toHaveBeenCalledTimes(1)
    expect(api.reminders.uploadImage.mock.calls[0][0]).toBe(7)
    expect(onChange.mock.calls[0][0].map((x) => x.id)).toEqual([1, 9])
  })

  it('hazırlama hatası çevrilir, yükleme yapılmaz', async () => {
    prepareImage.mockRejectedValue(new ImagePrepError('te.img.errPdf'))
    render(<ReminderImages reminder={rem()} editable />)
    pick('x.pdf')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-image-problem"]')).toBeTruthy())
    expect(api.reminders.uploadImage).not.toHaveBeenCalled()
  })

  it('sınır reddi kendi metniyle, yeniden deneme yok', async () => {
    api.reminders.uploadImage.mockResolvedValue({ success: false, status: 409, code: 'REMINDER_IMAGE_LIMIT' })
    render(<ReminderImages reminder={rem()} editable maxImages={8} />)
    pick()
    await waitFor(() => expect(screen.getByRole('alert')).toBeTruthy())
    expect(document.querySelector('[data-slot="rm-image-retry"]')).toBeNull()
  })

  it('geçici ret dosyayı tutar; "Yeniden dene" aynı dosyayı yollar; "Bırak" temizler', async () => {
    const onChange = vi.fn()
    api.reminders.uploadImage
      .mockResolvedValueOnce({ success: false, status: 503, error: 'Sunucu meşgul' })
      .mockResolvedValueOnce({ success: true, data: IMG(11) })
    render(<ReminderImages reminder={rem()} editable onChange={onChange} />)
    const f = pick()
    await waitFor(() => expect(document.querySelector('[data-slot="rm-image-retry"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-image-retry"]'))
    await waitFor(() => expect(onChange).toHaveBeenCalled())
    expect(api.reminders.uploadImage.mock.calls[1][1]).toBe(f)
    expect(document.querySelector('[data-slot="rm-image-problem"]')).toBeNull()
  })

  it('ağ hatası belirsiz sonuç sayılır; "Bırak" uyarıyı kaldırır', async () => {
    api.reminders.uploadImage.mockRejectedValue(new Error('net'))
    render(<ReminderImages reminder={rem()} editable />)
    pick()
    await waitFor(() => expect(document.querySelector('[data-slot="rm-image-drop"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-image-drop"]'))
    expect(document.querySelector('[data-slot="rm-image-problem"]')).toBeNull()
  })

  it('dolu hatırlatma: ekleme alanı yerine "dolu" notu', () => {
    render(<ReminderImages reminder={rem([IMG(1), IMG(2)])} editable maxImages={2} />)
    expect(document.querySelector('[data-slot="rm-image-full"]')).toBeTruthy()
    expect(document.querySelector('[data-slot="rm-image-add"]')).toBeNull()
  })

  it('silme onayla gider ve listeden çıkar; ret sunucu metniyle', async () => {
    const onChange = vi.fn()
    api.reminders.deleteImage
      .mockResolvedValueOnce({ success: true })
      .mockResolvedValueOnce({ success: false, status: 403, error: 'Yetkiniz yok' })
    render(<ReminderImages reminder={rem([IMG(1), IMG(2)])} editable onChange={onChange} />)
    fireEvent.click(document.querySelectorAll('[data-slot="rm-image-delete"]')[0])
    const confirm = async () => {
      const dlg = await screen.findByRole('alertdialog').catch(() => screen.findByRole('dialog'))
      fireEvent.click(within(dlg).getByRole('button', { name: new RegExp(`${EN['rm.img.deleteConfirm']}|${TR['rm.img.deleteConfirm']}`) }))
    }
    await confirm()
    await waitFor(() => expect(onChange).toHaveBeenCalled())
    expect(onChange.mock.calls[0][0].map((x) => x.id)).toEqual([2])
    await waitFor(() => expect(screen.queryByRole('alertdialog') ?? screen.queryByRole('dialog')).toBeNull())
    fireEvent.click(document.querySelectorAll('[data-slot="rm-image-delete"]')[1])
    await confirm()
    await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('Yetkiniz yok'))
  })

  it('küçük resme tıklayınca büyük görünüm açılır', async () => {
    render(<ReminderImages reminder={rem([IMG(1)])} editable={false} />)
    fireEvent.click(document.querySelector('[data-slot="rm-image"] button'))
    await waitFor(() => expect(document.querySelector('[role="dialog"]')).toBeTruthy())
  })
})

describe('ReminderImages — saf yardımcılar', () => {
  it('uploadFailureText: sınır kodları, belirsiz sonuç, sunucu metni, yedek', () => {
    expect(uploadFailureText({ code: 'REMINDER_IMAGE_LIMIT' }, t, 8)).toBe('rm.img.errLimit|8')
    expect(uploadFailureText({ code: 'REMINDER_IMAGE_TOTAL_LIMIT' }, t, 8)).toBe('rm.img.errTotal|8')
    expect(uploadFailureText({ code: 'RATE_LIMITED', status: 429 }, t, 8)).toBe('rm.img.errRate|8')
    expect(uploadFailureText({ success: false, status: 0, code: 'NETWORK_ERROR' }, t, 8)).toBe('rm.img.unsure')
    expect(uploadFailureText({ success: false, status: 400, error: 'Bozuk dosya' }, t, 8)).toBe('Bozuk dosya')
    expect(uploadFailureText({ success: false, status: 400 }, t, 8)).toBe('te.img.uploadError')
  })

  it('uploadRetryable: sınır / yok reddi hayır, 5xx / ağ / hız sınırı evet', () => {
    expect(uploadRetryable({ code: 'REMINDER_IMAGE_LIMIT' })).toBe(false)
    expect(uploadRetryable({ code: 'NOT_FOUND', status: 404 })).toBe(false)
    expect(uploadRetryable({ success: false, status: 500 })).toBe(true)
    expect(uploadRetryable({ success: false, status: 0, code: 'NETWORK_ERROR' })).toBe(true)
    expect(uploadRetryable({ code: 'RATE_LIMITED', status: 429 })).toBe(true)
    expect(uploadRetryable({ success: false, status: 400 })).toBe(false)
  })

  it('prepareForUpload: başarı, bayt parametreli hata, beklenmeyen hata', async () => {
    const f = new File(['x'], 'a.png', { type: 'image/png' })
    expect(await prepareForUpload(f, t, 'tr')).toEqual({ ok: true, file: f })
    prepareImage.mockRejectedValueOnce(new ImagePrepError('te.img.errTooBig', [3 * 1048576]))
    const big = await prepareForUpload(f, t, 'tr')
    expect(big.ok).toBe(false)
    expect(big.message).toMatch(/^te\.img\.errTooBig\|3 MB$/)
    prepareImage.mockRejectedValueOnce(new Error('boom'))
    expect((await prepareForUpload(f, t, 'en')).message).toBe('te.img.errBrowser')
  })

  it('pasteKey bir kısayol döner', () => {
    expect(['Ctrl+V', '⌘V']).toContain(pasteKey())
  })
})

describe('ReminderImages — sonucu bilinmeyen yüklemenin yeniden denemesi (2026-12-24)', () => {
  it('önce kayıt okunur: görsel kaydolmuşsa listeye alınır, İKİNCİ kez yüklenmez', async () => {
    const onChange = vi.fn()
    api.reminders.uploadImage.mockResolvedValueOnce({ success: false, status: 504, code: 'GATEWAY_TIMEOUT' })
    api.reminders.get.mockResolvedValueOnce({ success: true, data: { id: 7, images: [
      IMG(1), { id: 12, file_name: 'ekran.png', size_bytes: 4, width: 800, height: 600 },
    ] } })
    render(<ReminderImages reminder={rem([IMG(1)])} editable onChange={onChange} />)
    pick('ekran.png')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-image-retry"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-image-retry"]'))
    await waitFor(() => expect(onChange).toHaveBeenCalled())
    expect(onChange.mock.calls[0][0].map((x) => x.id)).toEqual([1, 12])
    expect(api.reminders.uploadImage).toHaveBeenCalledTimes(1)
    expect(api.reminders.get).toHaveBeenCalledWith(7)
    expect(document.querySelector('[data-slot="rm-image-info"]')).toBeTruthy()
    expect(document.querySelector('[data-slot="rm-image-retry"]')).toBeNull()
  })

  it('kayıtta yükleme yoksa (ya da okunamazsa) aynı dosya yeniden yüklenir', async () => {
    const onChange = vi.fn()
    api.reminders.uploadImage
      .mockResolvedValueOnce({ success: false, status: 0, code: 'NETWORK_ERROR' })
      .mockResolvedValueOnce({ success: true, data: IMG(13) })
    // Aynı adda ama başka boyutta görsel başkasınındır — eşleşmez
    api.reminders.get.mockResolvedValueOnce({ success: true, data: { id: 7, images: [{ id: 12, file_name: 'ekran.png', size_bytes: 999 }] } })
    render(<ReminderImages reminder={rem()} editable onChange={onChange} />)
    const f = pick('ekran.png')
    await waitFor(() => expect(document.querySelector('[data-slot="rm-image-retry"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-image-retry"]'))
    await waitFor(() => expect(api.reminders.uploadImage).toHaveBeenCalledTimes(2))
    expect(api.reminders.uploadImage.mock.calls[1][1]).toBe(f)
    await waitFor(() => expect(onChange).toHaveBeenCalled())
  })

  it('belirsiz OLMAYAN geçici ret (429): okuma yapılmadan yeniden yüklenir', async () => {
    api.reminders.uploadImage
      .mockResolvedValueOnce({ success: false, status: 429, code: 'RATE_LIMITED' })
      .mockResolvedValueOnce({ success: true, data: IMG(14) })
    render(<ReminderImages reminder={rem()} editable onChange={vi.fn()} />)
    pick()
    await waitFor(() => expect(document.querySelector('[data-slot="rm-image-retry"]')).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="rm-image-retry"]'))
    await waitFor(() => expect(api.reminders.uploadImage).toHaveBeenCalledTimes(2))
    expect(api.reminders.get).not.toHaveBeenCalled()
  })

  it('storedImageName / findOwnUpload: sunucu dosya adı kuralı ve "kendi yüklemem" eşleşmesi', () => {
    expect(storedImageName('  C:\\Users\\a\\ekran.png ')).toBe('ekran.png')
    expect(storedImageName('dir/a\nb.png')).toBe('a b.png')
    expect(storedImageName('   ')).toBeNull()
    expect(storedImageName('x'.repeat(250))).toHaveLength(200)
    const file = { name: 'ekran.png', size: 4 }
    const server = [{ id: 1, file_name: 'ekran.png', size_bytes: 4 }, { id: 2, file_name: 'ekran.png', size_bytes: 4 }]
    expect(findOwnUpload(server, [1], file)?.id).toBe(2)          // bilinen görsel kendi yüklemem sayılmaz
    expect(findOwnUpload(server, [1, 2], file)).toBeNull()
    expect(findOwnUpload([{ id: 3, file_name: 'ekran.png', size_bytes: 5 }], [], file)).toBeNull()
    expect(findOwnUpload(null, [], file)).toBeNull()
  })
})
