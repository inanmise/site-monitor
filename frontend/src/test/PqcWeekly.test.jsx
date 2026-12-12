import { describe, it, expect, vi, beforeEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({ pqc: { weekly: vi.fn(), weeklySave: vi.fn() } }),
}))

import { api } from '../api/client'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import PqcWeeklyDialog from '../components/pqc/weekly/PqcWeeklyDialog.jsx'
import {
  WEEKLY_REASONS, WEEKLY_STATUSES, formOf, lastView, nextView, readFailureKind, saveOutcome, weeklyChanges, weeklyProblems,
} from '../components/pqc/weekly/pqcWeeklyModel.js'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const javaSrc = fs.readFileSync(path.join(root, 'backend/src/main/java/com/sitemonitor/service/crypto/PqcWeeklySummaryService.java'), 'utf8')

const LONG = 'Kurumsal İnternet Bankacılığı Ödeme Sistemleri ve Kart Altyapısı Takımı (Bireysel / Ticari — Canlı Ortam)'
const row = (o = {}) => ({ team_id: 7, team_name: 'Ödeme', enabled: false, mail: true, push: true, day: 1, time: '09:00',
  next_at: null, last: null, can_edit: true, ...o })

beforeEach(() => { vi.clearAllMocks() })

describe('pqcWeeklyModel', () => {
  it('neden ve durum kodları sunucuyla aynı (Java kaynağından okunur)', () => {
    const reasons = [...javaSrc.matchAll(/static final String R_[A-Z_]+ = "([A-Z_]+)"/g)].map((m) => m[1])
    expect(reasons).toEqual([...WEEKLY_REASONS])
    const statuses = [...javaSrc.matchAll(/static final String ST_[A-Z]+ = "([A-Z]+)"/g)].map((m) => m[1])
    expect([...statuses].sort()).toEqual([...WEEKLY_STATUSES].sort())
    for (const d of [TR, EN]) {
      for (const r of WEEKLY_REASONS) expect(d[`pqc.wk.reason.${r}`]).toBeTruthy()
      for (const s of WEEKLY_STATUSES) expect(d[`pqc.wk.status.${s}`]).toBeTruthy()
      for (const k of ['userpush.trigger.PQC_RECOVERY', 'userpush.trigger.PQC_WEEKLY']) expect(d[k]).toBeTruthy()
    }
  })

  it('form, yalnız değişen alanlar, doğrulama', () => {
    expect(formOf({ day: 9, time: '25:00' })).toEqual({ enabled: false, mail: true, push: true, day: 1, time: '09:00' })
    const r = row()
    expect(weeklyChanges(formOf(r), r)).toEqual({})
    expect(weeklyChanges({ ...formOf(r), enabled: true, time: '14:30' }, r)).toEqual({ enabled: true, time: '14:30' })
    expect(weeklyProblems({ enabled: true, mail: false, push: false, time: '09:00' })).toEqual({ channels: 'pqc.wk.err.channels' })
    expect(weeklyProblems({ enabled: false, mail: false, push: false, time: '9:5' })).toEqual({ time: 'pqc.wk.err.time' })
  })

  it('son gönderim, sıradaki gönderim ve sonuç sınıfları; bilinmeyen kod genel metin', () => {
    expect(lastView(null)).toBeNull()
    expect(lastView({ status: 'SENT' })).toMatchObject({ tone: 'success', reasonKey: null })
    expect(lastView({ status: 'SKIPPED', reason: 'MISSED' })).toMatchObject({ tone: 'neutral', reasonKey: 'pqc.wk.reason.MISSED' })
    expect(lastView({ status: 'WAT', reason: 'XYZ' })).toMatchObject({ status: 'UNKNOWN', tone: 'danger', reasonKey: 'pqc.wk.reason.other' })
    const now = Date.parse('2027-02-22T06:00:00Z')
    expect(nextView(row(), now)).toEqual({ kind: 'off' })
    expect(nextView(row({ enabled: true, next_at: '2027-02-22T05:00:00Z' }), now)).toEqual({ kind: 'soon' })
    expect(nextView(row({ enabled: true, next_at: '2027-03-01T06:00:00Z' }), now)).toMatchObject({ kind: 'at', time: '09:00', dow: 1 })
    expect(nextView(row({ enabled: true, next_at: null }), now)).toEqual({ kind: 'unknown' })
    expect(readFailureKind({ status: 404, code: 'NOT_FOUND' })).toBe('unsupported')
    expect(readFailureKind({ status: 405 })).toBe('unsupported')
    expect(readFailureKind({ status: 403 })).toBe('forbidden')
    expect(readFailureKind({ status: 503 })).toBe('failed')
    expect(saveOutcome({ success: true, data: { changed: false } })).toEqual({ kind: 'ok', changed: false })
    expect(saveOutcome({ success: false, status: 400, field: 'time', error: 'x' })).toMatchObject({ kind: 'field', field: 'time' })
    expect(saveOutcome({ success: false, status: 404, code: 'TEAM_NOT_FOUND' }).kind).toBe('gone')
    expect(saveOutcome({ success: false, status: 404, code: 'NOT_FOUND' }).kind).toBe('unsupported')
  })
})

describe('PqcWeeklyDialog', () => {
  it('liste: uzun ad tam, yönetilen düzenlenir, yönetilmeyen salt okunur; kaydet yalnız değişeni gönderir', async () => {
    api.pqc.weekly.mockResolvedValue({ success: true, data: { teams: [
      row({ team_id: 7, team_name: LONG }),
      row({ team_id: 8, team_name: 'Kanal', can_edit: false, enabled: true, day: 3, time: '10:30', last: { status: 'SENT', at: '2027-02-17T07:30:00Z' } }),
    ], truncated: false } })
    api.pqc.weeklySave.mockResolvedValue({ success: true, data: { ...row({ team_id: 7, team_name: LONG, enabled: true }), changed: true } })
    render(<PqcWeeklyDialog open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-list"]')).toHaveAttribute('data-state', 'ok'))
    const cards = document.querySelectorAll('[data-slot="pqc-wk-team"]')
    expect(cards).toHaveLength(2)
    expect(cards[0].querySelector('[data-slot="pqc-wk-team-name"]')).toHaveTextContent(LONG)
    expect(cards[1].querySelector('[data-slot="pqc-wk-readonly"]')).toBeTruthy()
    expect(cards[1].querySelector('[data-slot="pqc-wk-save"]')).toBeNull()
    expect(cards[1].querySelector('[data-slot="pqc-wk-last"]')).toHaveAttribute('data-status', 'SENT')

    const save = cards[0].querySelector('[data-slot="pqc-wk-save"]')
    expect(save).toBeDisabled()
    fireEvent.click(within(cards[0]).getByRole('switch'))
    expect(save).not.toBeDisabled()
    fireEvent.click(save)
    await waitFor(() => expect(api.pqc.weeklySave).toHaveBeenCalledWith(7, { enabled: true }))
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-team"]')).toHaveAttribute('data-enabled', 'true'))
  })

  it('iki kanal kapalı açık özet istekten önce durdurulur; sunucu alan hatası alanın altında', async () => {
    api.pqc.weekly.mockResolvedValue({ success: true, data: { teams: [row({ enabled: true })] } })
    api.pqc.weeklySave.mockResolvedValue({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'time', error: 'Saat SS:DD biçiminde olmalı (ör. 09:00).' })
    render(<PqcWeeklyDialog open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-team"]')).toBeTruthy())
    const card = document.querySelector('[data-slot="pqc-wk-team"]')
    fireEvent.click(card.querySelector('[data-slot="pqc-wk-mail"] button'))
    fireEvent.click(card.querySelector('[data-slot="pqc-wk-push"] button'))
    fireEvent.click(card.querySelector('[data-slot="pqc-wk-save"]'))
    expect(await within(card).findByRole('alert')).toHaveTextContent(/kanal|channel/i)
    expect(api.pqc.weeklySave).not.toHaveBeenCalled()

    fireEvent.click(card.querySelector('[data-slot="pqc-wk-mail"] button'))
    fireEvent.change(card.querySelector('[data-slot="pqc-wk-time"]'), { target: { value: '14:30' } })
    fireEvent.click(card.querySelector('[data-slot="pqc-wk-save"]'))
    await waitFor(() => expect(api.pqc.weeklySave).toHaveBeenCalledWith(7, { push: false, time: '14:30' }))
    expect(await within(card).findByText(/SS:DD|HH:mm/)).toBeTruthy()
  })

  it('okunamayan liste "okunamadı + tekrar dene" (asla boş liste); eski sunucu "bu sürümde yok"; takım yoksa açıklama', async () => {
    api.pqc.weekly.mockResolvedValueOnce({ success: false, status: 503, code: 'DB_UNAVAILABLE' })
    const r1 = render(<PqcWeeklyDialog open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-list"]')).toHaveAttribute('data-state', 'failed'))
    api.pqc.weekly.mockResolvedValueOnce({ success: true, data: { teams: [row()] } })
    fireEvent.click(screen.getByRole('button', { name: /tekrar|try again/i }))
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-list"]')).toHaveAttribute('data-state', 'ok'))
    r1.unmount()

    api.pqc.weekly.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    const r2 = render(<PqcWeeklyDialog open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-list"]')).toHaveAttribute('data-state', 'unsupported'))
    r2.unmount()

    api.pqc.weekly.mockResolvedValueOnce({ success: true, data: { teams: [] } })
    render(<PqcWeeklyDialog open onClose={() => {}} />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-wk-list"]')).toHaveAttribute('data-state', 'ok'))
    expect(document.querySelector('[data-slot="pqc-wk-team"]')).toBeNull()
  })
})
