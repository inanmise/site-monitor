import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'

vi.mock('../utils/accountInactive.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, assignLocation: vi.fn() }
})

import { api } from '../api/client.js'
import { assignLocation } from '../utils/accountInactive.js'
import { OWNER_KEY } from '../utils/personalStorage.js'
import { activityUserKey } from '../utils/crossTabActivity.js'
import { APPLY_VIEW_EVENT } from '../utils/navigate.js'
import {
  RESUME_KEY, RESUME_MAX_AGE_MS, RESUME_PATH_MAX, clearResume, hasDeepLink, readResume, rememberResume, resumeTarget,
  takeResumeForLogin,
} from '../utils/sessionResume.js'
import ResumeStrip from '../components/ResumeStrip.jsx'

/**
 * "Kaldığınız yere dönün" (2026-12-03, D1): yalnız AYNI KÖKENLİ göreli yol + bilinen sekme yazılır (açık yönlendirme
 * yok), sahip özetiyle; aynı kişi + başka derin bağlantı yok → tek seferlik teklif; başka kişi / eski kayıt → silinir.
 */
beforeEach(() => { sessionStorage.clear(); localStorage.clear() })
afterEach(() => { sessionStorage.clear(); localStorage.clear(); vi.restoreAllMocks() })

describe('resumeTarget — yalnız uygulama içi göreli yol', () => {
  it.each([
    ['https://evil.example.com/?tab=alerthistory'],
    ['//evil.example.com/?tab=alerthistory'],
    ['/\\evil.example.com/?tab=alerthistory'],
    ['javascript:alert(1)'],
    ['/foo?tab=alerthistory'],          // uygulama kabuğu değil
    ['/?tab=bilinmeyen'],               // bilinmeyen sekme
    ['/'],                              // sekmesiz = Pano
    ['/?tab=dashboard'],                // yalın Pano: dönülecek yer değil
    ['/?tab=channelreports&te_view=images&te_rep=5'],   // görsel paneli penceresi
    ['/?tab=oncallroutines&or_view=images&or_team=2'],
    [''],
  ])('%s → null', (raw) => { expect(resumeTarget(raw)).toBeNull() })

  it('tek kullanımlıklar düşer (session, n_call, open, act=ack); Aktivite act=<id> ve süzgeçler kalır', () => {
    expect(resumeTarget('/?tab=alerthistory&view=closed&alert=5&act=ack&session=expired&n_call=1')).toEqual({
      path: '/?tab=alerthistory&view=closed&alert=5', tab: 'alerthistory', params: { view: 'closed', alert: '5' } })
    expect(resumeTarget('/?tab=activity&act=812&atype=PING').params).toEqual({ act: '812', atype: 'PING' })
    expect(resumeTarget('/index.html?tab=dashboard&q=pay').path).toBe('/?tab=dashboard&q=pay')
    expect(resumeTarget(`/?tab=all&q=${'x'.repeat(RESUME_PATH_MAX)}`)).toBeNull()
  })
})

describe('rememberResume / takeResumeForLogin', () => {
  const href = '/?tab=incidents&inc_rec=1'

  it('sahip yoksa yazılmaz; sahip varsa yalnız özeti yazılır (kullanıcı adı depoda yok)', () => {
    expect(rememberResume({ href })).toBe(false)
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    expect(rememberResume({ href, now: 1000 })).toBe(true)
    const raw = sessionStorage.getItem(RESUME_KEY)
    expect(raw).not.toMatch(/ayse/)
    expect(JSON.parse(raw)).toEqual({ v: 1, u: activityUserKey('ayse.yilmaz'), path: '/?tab=incidents&inc_rec=1', at: 1000 })
  })

  it('aynı kişi + adreste yalnız session=expired → teklif (tek seferlik); ikinci okuma null', () => {
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    rememberResume({ href, now: 1000 })
    expect(takeResumeForLogin('ayse.yilmaz', { search: '?session=expired', now: 2000 }))
      .toEqual({ path: '/?tab=incidents&inc_rec=1', tab: 'incidents', params: { inc_rec: '1' } })
    expect(sessionStorage.getItem(RESUME_KEY)).toBeNull()
    expect(takeResumeForLogin('ayse.yilmaz', { search: '', now: 2000 })).toBeNull()
  })

  it('başka kişi girerse kayıt silinir ve teklif yok', () => {
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    rememberResume({ href, now: 1000 })
    expect(takeResumeForLogin('mehmet.demir', { search: '?session=expired', now: 2000 })).toBeNull()
    expect(sessionStorage.getItem(RESUME_KEY)).toBeNull()
  })

  it('adreste başka derin bağlantı varsa (e-posta bağlantısı) teklif yok, kayıt silinir', () => {
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    rememberResume({ href, now: 1000 })
    expect(takeResumeForLogin('ayse.yilmaz', { search: '?tab=alerthistory&alert=9&act=ack', now: 2000 })).toBeNull()
    expect(sessionStorage.getItem(RESUME_KEY)).toBeNull()
    expect(hasDeepLink('?session=expired')).toBe(false)
    expect(hasDeepLink('')).toBe(false)
    expect(hasDeepLink('?tab=help')).toBe(true)
  })

  it('12 saatten eski, gelecekteki, bozuk ya da elle değiştirilmiş (dış adres) kayıt yok sayılır ve silinir', () => {
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    rememberResume({ href, now: 1000 })
    expect(readResume(1000 + RESUME_MAX_AGE_MS + 1)).toBeNull()
    expect(sessionStorage.getItem(RESUME_KEY)).toBeNull()
    rememberResume({ href, now: 10_000_000 })
    expect(readResume(1000)).toBeNull()   // saat geri gitti / gelecekten kayıt
    sessionStorage.setItem(RESUME_KEY, '{bozuk')
    expect(readResume(1000)).toBeNull()
    sessionStorage.setItem(RESUME_KEY, JSON.stringify({ v: 1, u: activityUserKey('ayse.yilmaz'), path: '//evil.example.com/?tab=help', at: 1000 }))
    expect(takeResumeForLogin('ayse.yilmaz', { search: '', now: 2000 })).toBeNull()
    clearResume()
  })
})

describe('api/client — 401 düşüşünde sayfa kaydedilir', () => {
  beforeEach(() => {
    vi.mocked(assignLocation).mockClear()
    global.fetch = vi.fn().mockResolvedValue({ status: 401, ok: false, json: () => Promise.resolve({ success: false, error: 'Session superseded' }) })
  })
  afterEach(() => { window.history.replaceState({}, '', '/') })

  it('oturum açıkken 401 → yönlendirmeden önce bulunulan göreli yol yazılır', async () => {
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    window.history.replaceState({}, '', '/?tab=storms&sf_team=3#x')
    sessionStorage.setItem('sm.session.active', '1')
    expect(await api.getCertificates()).toBeNull()
    expect(assignLocation).toHaveBeenCalledWith('/?session=expired')
    expect(JSON.parse(sessionStorage.getItem(RESUME_KEY)).path).toBe('/?tab=storms&sf_team=3')
  })

  it('açılıştaki 401 (oturum bayrağı yok) hiçbir şey yazmaz', async () => {
    localStorage.setItem(OWNER_KEY, 'ayse.yilmaz')
    window.history.replaceState({}, '', '/?tab=storms')
    await api.getCertificates()
    expect(sessionStorage.getItem(RESUME_KEY)).toBeNull()
  })
})

describe('ResumeStrip', () => {
  it('sayfa adını söyler; tek tık görünümü uygular (applyTabView), kapatma hiçbir yere götürmez', () => {
    const seen = []
    const h = (e) => seen.push(e.detail)
    window.addEventListener(APPLY_VIEW_EVENT, h)
    const done = vi.fn()
    const { rerender } = render(<ResumeStrip target={{ tab: 'incidents', params: { inc_rec: '1' } }} onDone={done} />)
    const strip = document.querySelector('[data-slot="resume-strip"]')
    expect(strip).toHaveAttribute('data-tab', 'incidents')
    expect(strip).toHaveTextContent(/Return to where you left off: Incidents/)
    fireEvent.click(screen.getByRole('button', { name: /Close — stay on this page/ }))
    expect(done).toHaveBeenCalledTimes(1)
    expect(seen).toEqual([])
    fireEvent.click(screen.getByRole('button', { name: 'Go back to the page' }))
    expect(seen).toEqual([{ tab: 'incidents', params: { inc_rec: '1' } }])
    expect(done).toHaveBeenCalledTimes(2)
    window.removeEventListener(APPLY_VIEW_EVENT, h)
    rerender(<ResumeStrip target={null} onDone={done} />)
    expect(document.querySelector('[data-slot="resume-strip"]')).toBeNull()
  })
})
