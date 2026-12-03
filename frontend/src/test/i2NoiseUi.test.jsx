import { describe, it, expect, vi } from 'vitest'
import { fireEvent, screen } from '@testing-library/react'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { render } from './test-utils.jsx'
import MaintenanceVerifyNote, { VERIFY_STATES, verifyNoteModel } from '../components/maintenance/MaintenanceVerifyNote.jsx'
import { VerifyAtEndOption, buildPayload, formFromWindow, EMPTY_FORM } from '../components/maintenance/MaintenanceEditor.jsx'
import { FLAP_BRAKE_KINDS, FlapBadge } from '../components/admin/alerts/AlertBadges.jsx'

// İ2 (2026-12-03) arayüz parçaları: bakım sonu doğrulaması (§10) seçeneği + liste notu, titreşim rozeti (§14).

const HERE = path.dirname(fileURLToPath(import.meta.url))
const JAVA = (rel) => fs.readFileSync(path.resolve(HERE, '../../../backend/src/main/java/com/sitemonitor', rel), 'utf8')

describe('bakım sonu doğrulaması — durum kodları ve görünüm modeli', () => {
  it('durum kodları sunucunun ST_* sabitleriyle aynı', () => {
    const src = JAVA('service/noise/MaintenanceEndVerifier.java')
    const java = [...src.matchAll(/public static final String ST_[A-Z]+ = "([A-Z]+)"/g)].map((m) => m[1])
    expect([...VERIFY_STATES].sort()).toEqual(java.sort())
  })

  it('seçenek kapalı pencere çizilmez; okunamayan sonuç "yok" denmez; bilinmeyen / eksik sayı asla başarı tonu değil', () => {
    expect(verifyNoteModel({ verify_at_end: false })).toBeNull()
    expect(verifyNoteModel(null)).toBeNull()
    expect(verifyNoteModel({ verify_at_end: true, last_verify_error: true })).toMatchObject({ kind: 'error', tone: 'muted' })
    expect(verifyNoteModel({ verify_at_end: true })).toMatchObject({ kind: 'none', tone: 'muted' })
    expect(verifyNoteModel({ verify_at_end: true, last_verify: { state: 'WAITING' } })).toMatchObject({ kind: 'waiting', tone: 'info' })
    expect(verifyNoteModel({ verify_at_end: true, last_verify: { state: 'TUHAF' } })).toMatchObject({ kind: 'unknown', tone: 'muted' })
    const done = (counts, state = 'SENT') => verifyNoteModel({ verify_at_end: true, last_verify: { state, counts } })
    expect(done({ total: 3, healthy: 3, failing: 0, unchecked: 0 })).toMatchObject({ kind: 'done', tone: 'success' })
    expect(done({ total: 3, healthy: 2, failing: 1, unchecked: 0 })).toMatchObject({ tone: 'warning' })
    expect(done({ total: 3, healthy: 2, failing: 0, unchecked: 1 })).toMatchObject({ tone: 'muted' })
    expect(done({ total: 3, healthy: 3, failing: 0 })).toMatchObject({ tone: 'muted' })   // bekleyen bilinmiyor
    expect(done(null)).toMatchObject({ kind: 'done', tone: 'muted' })                      // eski biçim / okunamadı
    expect(done({ total: 2, healthy: 2, failing: 0, unchecked: 0 }, 'PARTIAL')).toMatchObject({ tone: 'success' })
    expect(done({ total: 2 }, 'FAILED')).toMatchObject({ kind: 'failed', tone: 'warning' })
    expect(done({ total: 2 }, 'SKIPPED')).toMatchObject({ kind: 'skipped', tone: 'muted' })
  })

  it('not sayıları kendi dilinde yazar, ham kod basmaz', () => {
    const w = { verify_at_end: true, timezone: 'Europe/Istanbul', last_verify: {
      state: 'SENT', occurrence_end: '2026-12-03T10:00:00', counts: { total: 4, healthy: 2, failing: 1, unchecked: 1, open_alarms: null } } }
    const { container } = render(<MaintenanceVerifyNote w={w} />)
    const el = container.querySelector('[data-slot="mw-verify"]')
    expect(el.dataset.kind).toBe('done')
    expect(el.dataset.tone).toBe('warning')
    expect(el.textContent).toMatch(/2/)
    expect(el.textContent).not.toMatch(/SENT|mw\.verify/)
  })
})

describe('bakım sonu doğrulaması — okunamayan ve duraklatılmış izlemeler (inceleme 2026-12-03, ORTA-8)', () => {
  it('okunamayan izleme varken sonuç temiz sayılmaz; iki sayı da kendi dilinde yazılır', () => {
    const counts = { total: 4, healthy: 3, failing: 0, unchecked: 0, unreadable: 1, paused: 2, open_alarms: 0 }
    expect(verifyNoteModel({ verify_at_end: true, last_verify: { state: 'SENT', counts } })).toMatchObject({ kind: 'done', tone: 'muted' })
    expect(verifyNoteModel({ verify_at_end: true, last_verify: { state: 'SENT', counts: { ...counts, unreadable: 0 } } }))
      .toMatchObject({ tone: 'success' })
    const w = { verify_at_end: true, timezone: 'Europe/Istanbul', last_verify: { state: 'SENT', occurrence_end: '2026-12-03T10:00:00', counts } }
    const { container } = render(<MaintenanceVerifyNote w={w} />)
    const el = container.querySelector('[data-slot="mw-verify"]')
    expect(el.dataset.tone).toBe('muted')
    expect(el.textContent).toMatch(/okunamayan: 1|unreadable: 1/)
    expect(el.textContent).toMatch(/kontrol edilmeyen: 2|not checked: 2/)
    expect(el.textContent).not.toMatch(/mw\.verify/)
  })

  it('eski sunucu (sayılarda unreadable / paused yok) bugünkü metni yazar', () => {
    const w = { verify_at_end: true, timezone: 'Europe/Istanbul', last_verify: { state: 'SENT', occurrence_end: '2026-12-03T10:00:00',
      counts: { total: 2, healthy: 2, failing: 0, unchecked: 0 } } }
    const { container } = render(<MaintenanceVerifyNote w={w} />)
    const el = container.querySelector('[data-slot="mw-verify"]')
    expect(el.dataset.tone).toBe('success')
    expect(el.textContent).not.toMatch(/okunamayan:|kontrol edilmeyen:|unreadable:|not checked:/)
  })
})

describe('bakım formu — "Bitişte doğrula ve özet gönder"', () => {
  it('varsayılan kapalı; pencereden okunur; gövdeye girer; "tüm izlemeler"de kapalı gönderilir', () => {
    expect(EMPTY_FORM.verifyAtEnd).toBe(false)
    expect(formFromWindow({ verify_at_end: true, start_at: '2026-12-03T10:00:00', duration_minutes: 60 }).verifyAtEnd).toBe(true)
    expect(formFromWindow({ start_at: '2026-12-03T10:00:00', duration_minutes: 60 }).verifyAtEnd).toBe(false)
    const f = { ...EMPTY_FORM, name: 'x', targets: ['http:https://a'], startAt: '2026-12-03T10:00:00', endAt: '2026-12-03T11:00:00', verifyAtEnd: true }
    expect(buildPayload(f, []).verifyAtEnd).toBe(true)
    expect(buildPayload({ ...f, allMonitors: true }, []).verifyAtEnd).toBe(false)
    expect(buildPayload({ ...f, verifyAtEnd: false }, []).verifyAtEnd).toBe(false)
  })

  it('kutu tıklanınca değişir; "tüm izlemeler"de kilitli ve nedeni yazılı; sunucu hatası kutunun altında', () => {
    const onChange = vi.fn()
    const { container, rerender } = render(<VerifyAtEndOption checked={false} onChange={onChange} allMonitors={false} />)
    const box = screen.getByRole('checkbox')
    fireEvent.click(box)
    expect(onChange).toHaveBeenCalledWith(true)
    rerender(<VerifyAtEndOption checked onChange={onChange} allMonitors />)
    expect(screen.getByRole('checkbox')).toBeDisabled()
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    rerender(<VerifyAtEndOption checked onChange={onChange} allMonitors={false} error="Sunucu reddetti" />)
    expect(container.querySelector('[data-field="verifyAtEnd"]').textContent).toContain('Sunucu reddetti')
    expect(screen.getByRole('checkbox')).toHaveAttribute('aria-invalid', 'true')
  })
})

describe('titreşim rozeti', () => {
  it('karar adları sunucunun FlapBrake.Decision değerleriyle aynı (NONE hariç)', () => {
    const src = JAVA('service/noise/FlapBrake.java')
    const m = /enum Decision\s*\{([^}]*)\}/.exec(src)
    expect(m, 'FlapBrake.Decision okunamadı').not.toBeNull()
    const names = m[1].split(',').map((x) => x.replace(/\/\/.*$/gm, '').replace(/\/\*[\s\S]*?\*\//g, '').trim()).filter(Boolean)
    expect(names.filter((n) => n !== 'NONE').sort()).toEqual([...FLAP_BRAKE_KINDS].sort())
  })

  it('bilinen karar rozet çizer, bilinmeyen / boş çizmez', () => {
    const { container, rerender } = render(<FlapBadge brake="NOTICE" />)
    expect(container.querySelector('[data-slot="alert-flap"]').dataset.flap).toBe('NOTICE')
    rerender(<FlapBadge brake="SUPPRESSED" />)
    expect(container.querySelector('[data-slot="alert-flap"]').dataset.flap).toBe('SUPPRESSED')
    rerender(<FlapBadge brake={null} />)
    expect(container.querySelector('[data-slot="alert-flap"]')).toBeNull()
    rerender(<FlapBadge brake="NONE" />)
    expect(container.querySelector('[data-slot="alert-flap"]')).toBeNull()
  })
})
