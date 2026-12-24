import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'
import { FIELD_MAX, alertSummary, buildSummary, incidentSummary, mdEscape, nocRowSummary, oneLine } from '../utils/shareSummary.js'
import CopySummaryMenu from '../components/ui/CopySummaryMenu.jsx'

/**
 * "Özeti kopyala" (2026-12-03, D1): düz metin + Markdown; yalnız ekranda görünen alanlar — kişi adı / telefon / e-posta
 * (sahiplenen, çözen, bilgilendirilenler, nöbetçi, arayan / aranan) ASLA özete girmez.
 */
const mkT = (dict) => (key, ...args) => {
  const v = dict[key]
  if (v == null) return key
  return String(v).replace(/\{(\d+)\}/g, (_, i) => String(args[Number(i)] ?? ''))
}
const tEn = mkT(EN)
const tTr = mkT(TR)
const NOW = Date.parse('2026-12-03T10:00:00Z')
const PEOPLE = ['ayse.yilmaz', 'Ayşe Yılmaz', 'mehmet@example.com', '0532', 'Mehmet Demir', 'Nöbetçi Kişi']

const ALERT = {
  id: 4812, domain: 'pay_api.example.com', alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL', resolved: false,
  acknowledged: true, acknowledged_by: 'ayse.yilmaz', created_at: '2026-12-03T08:00:00', team_id: 3,
  message: 'HTTP 503\n  Service   Unavailable', notified_contacts: '[{"name":"Mehmet Demir","email":"mehmet@example.com","phone":"0532"}]',
  resolved_by: 'Ayşe Yılmaz', oncall: { name: 'Nöbetçi Kişi', phone: '0532' },
}

describe('alertSummary', () => {
  it('düz metin: başlık, durum, önem, tür, takım, açılış, süre, ileti, bağlantı — kişi verisi yok', () => {
    const s = alertSummary(ALERT, { t: tEn, locale: 'en-GB', nowMs: NOW, teamName: 'Payments', link: 'https://sm.example.com/?tab=alerthistory&alert=4812' })
    expect(s.text.split('\n')[0]).toBe('Alarm #4812 — pay_api.example.com')
    expect(s.text).toMatch(/^Status: Open — acknowledged$/m)
    expect(s.text).toMatch(/^Severity: CRITICAL$/m)
    expect(s.text).toMatch(/^Team: Payments$/m)
    expect(s.text).toMatch(/^Open for: 2 h/m)
    expect(s.text).toMatch(/^Message: HTTP 503 Service Unavailable$/m)
    expect(s.text.split('\n').at(-1)).toBe('https://sm.example.com/?tab=alerthistory&alert=4812')
    expect(s.text).not.toMatch(/HTTP_DOWN/)
    for (const p of PEOPLE) { expect(s.text).not.toContain(p); expect(s.markdown).not.toContain(p) }
  })

  it('Markdown: kalın başlık, madde satırları, kaçırılmış alt çizgi, bağlantı', () => {
    const s = alertSummary(ALERT, { t: tEn, locale: 'en-GB', nowMs: NOW, link: 'https://sm.example.com/?tab=alerthistory&alert=4812' })
    const lines = s.markdown.split('\n')
    expect(lines[0]).toBe('**Alarm #4812 — pay\\_api.example.com**')
    expect(lines).toContain('- **Status:** Open — acknowledged')
    expect(lines.at(-1)).toBe('[Open in Site Monitor](https://sm.example.com/?tab=alerthistory&alert=4812)')
  })

  it('çözülmüş alarm Türkçe: "Çözüldü", süre ve çözülme zamanı; takım yoksa SY / UG adları; takım hiç yoksa "Takımsız"', () => {
    const resolved = { ...ALERT, resolved: true, acknowledged: false, resolved_at: '2026-12-03T09:30:00', team_id: null,
      sy_team_name: 'Ödeme SY', ug_team_name: 'Ödeme UG' }
    const s = alertSummary(resolved, { t: tTr, locale: 'tr-TR', nowMs: NOW })
    expect(s.text).toMatch(/^Durum: Çözüldü$/m)
    expect(s.text).toMatch(/^Süre: 1 sa 30 dk$/m)
    expect(s.text).toMatch(/^Çözülme zamanı: /m)
    expect(s.text).toMatch(/Ödeme SY/)
    expect(s.text).toMatch(/Ödeme UG/)
    expect(alertSummary({ ...resolved, sy_team_name: null, ug_team_name: null }, { t: tTr, locale: 'tr-TR', nowMs: NOW }).text).toMatch(/^Takım: Takımsız$/m)
    // Takım kimliği VAR ama ad bilinmiyor → satır yazılmaz ("Takımsız" uydurulmaz); satırın kendi adı varsa o
    const unknownName = alertSummary({ ...ALERT, team_id: 3, team_name: null }, { t: tEn, locale: 'en-GB', nowMs: NOW })
    expect(unknownName.text).not.toMatch(/^Team:/m)
    expect(alertSummary({ ...ALERT, team_id: 3, team_name: 'Ödeme' }, { t: tEn, locale: 'en-GB', nowMs: NOW }).text).toMatch(/^Team: Ödeme$/m)
  })

  it('bilinmeyen önem satırı atlanır (uydurma "açık" / "kritik" yok); http(s) olmayan bağlantı yazılmaz', () => {
    const s = alertSummary({ ...ALERT, alert_level: 'WEIRD' }, { t: tEn, locale: 'en-GB', nowMs: NOW, link: 'javascript:alert(1)' })
    expect(s.text).not.toMatch(/^Severity:/m)
    expect(s.text).not.toMatch(/javascript/)
    expect(s.markdown).not.toMatch(/javascript/)
  })
})

describe('incidentSummary / nocRowSummary', () => {
  it('olay: izleme adı başlıkta, hedef ayrı satır, kök neden kodu; çözen kişi yok', () => {
    const inc = { id: 77, domain: 'db.example.com', monitor: { name: 'DB sorgusu', type: 'dbquery' }, status: 'resolved',
      alert_level: 'HIGH', alert_type: 'DBQUERY_FAIL', team_name: 'Veri', root_cause: { code: 'DB_TIMEOUT', category: 'db' },
      started_at: '2026-12-03T07:00:00', resolved_at: '2026-12-03T07:20:00', resolved_by: 'Ayşe Yılmaz', message: 'timeout' }
    const s = incidentSummary(inc, { t: tEn, locale: 'en-GB', nowMs: NOW, link: 'https://sm.example.com/?tab=incidents&incident=77' })
    expect(s.text.split('\n')[0]).toBe('Incident #77 — DB sorgusu')
    expect(s.text).toMatch(/^Target: db\.example\.com$/m)
    expect(s.text).toMatch(/^Root cause: DB_TIMEOUT$/m)
    expect(s.text).toMatch(/^Lasted: 20 min$/m)
    expect(s.text).not.toContain('Ayşe')
  })

  it('7/24 satırı: iletim zamanı ve arama SAYISI; aranan / arayan kişi adları yok', () => {
    const row = { id: 9, domain: 'a.example.com', monitor: { name: 'Ana sayfa' }, alert_type: 'HTTP_DOWN', level: 'CRITICAL',
      resolved: false, created_at: '2026-12-03T09:00:00', team_name: 'Web', ug_team_name: 'Web UG', call_count: 2,
      noc: { sent_at: '2026-12-03T09:01:00' }, last_call: { contacted_name: 'Mehmet Demir', created_by_name: 'Ayşe Yılmaz', outcome: 'REACHED' } }
    const s = nocRowSummary(row, { t: tEn, locale: 'en-GB', nowMs: NOW })
    expect(s.text).toMatch(/^Team: Web · UG Team: Web UG$/m)
    expect(s.text).toMatch(/^24\/7 team: Sent: /m)
    expect(s.text).toMatch(/^Call records: 2$/m)
    for (const p of PEOPLE) expect(s.text + s.markdown).not.toContain(p)
    const quiet = nocRowSummary({ ...row, noc: null, call_count: 0, last_call: null, team_name: null, ug_team_name: null }, { t: tEn, locale: 'en-GB', nowMs: NOW })
    expect(quiet.text).toMatch(/^24\/7 team: Not sent$/m)
    expect(quiet.text).toMatch(/^Call records: Not called$/m)
    expect(quiet.text).toMatch(/^Team: No team$/m)
  })

  it('prod kapısı 2026-12-24: takım kimliği VAR ama adı okunamadı → takım satırı yazılmaz, "Takımsız" uydurulmaz', () => {
    const inc = { id: 78, domain: 'db.example.com', monitor: { name: 'DB sorgusu', type: 'dbquery' }, status: 'ongoing',
      alert_level: 'HIGH', alert_type: 'DBQUERY_FAIL', team_id: 12, team_name: null, started_at: '2026-12-03T07:00:00' }
    for (const t of [tEn, tTr]) {
      const s = incidentSummary(inc, { t, locale: 'en-GB', nowMs: NOW })
      expect(s.text + s.markdown).not.toContain(t('sum.noTeam'))
      expect(s.text).not.toMatch(new RegExp(`^${t('sum.team')}:`, 'm'))
      // Gerçekten takımsız kayıt "Takımsız" der (eski davranış)
      const teamless = incidentSummary({ ...inc, team_id: null }, { t, locale: 'en-GB', nowMs: NOW })
      expect(teamless.text).toContain(`${t('sum.team')}: ${t('sum.noTeam')}`)
    }
    const row = { id: 10, domain: 'a.example.com', monitor: { name: 'Ana sayfa' }, alert_type: 'HTTP_DOWN', level: 'CRITICAL',
      resolved: false, created_at: '2026-12-03T09:00:00', team_id: 4, team_name: null, ug_team_id: null, ug_team_name: null }
    const s = nocRowSummary(row, { t: tEn, locale: 'en-GB', nowMs: NOW })
    expect(s.text).not.toMatch(/^Team:/m)
    expect(s.text).not.toContain('No team')
    const ugOnly = nocRowSummary({ ...row, team_id: null, ug_team_id: 8 }, { t: tEn, locale: 'en-GB', nowMs: NOW })
    expect(ugOnly.text).not.toContain('No team')
  })
})

describe('yardımcılar', () => {
  it('oneLine sınırlar ve vekil çifti bölmez; mdEscape özel karakterleri kaçırır; buildSummary boş satırları atlar', () => {
    expect(oneLine('a\n\n b')).toBe('a b')
    expect(oneLine('x'.repeat(FIELD_MAX + 10))).toHaveLength(FIELD_MAX)
    const emoji = `${'x'.repeat(FIELD_MAX - 2)}😀😀`
    expect(oneLine(emoji).endsWith('…')).toBe(true)
    expect(/[\ud800-\udbff]…$/.test(oneLine(emoji))).toBe(false)
    expect(mdEscape('a_b*c[d](e)#f|g+h~i<j>`k')).toBe('a\\_b\\*c\\[d\\](e)#f\\|g+h\\~i\\<j\\>\\`k')
    expect(buildSummary({ title: 'T', rows: [{ label: 'A', value: '' }, { label: 'B', value: null }, { label: 'C', value: 'x' }] }).text).toBe('T\nC: x')
  })
})

describe('CopySummaryMenu', () => {
  beforeEach(() => {
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: vi.fn().mockResolvedValue(undefined) } })
  })

  it('düz metin ve Markdown seçenekleri; seçim anında build çağrılır ve doğru biçim kopyalanır', async () => {
    const build = vi.fn(() => ({ text: 'düz', markdown: '**md**' }))
    render(<CopySummaryMenu build={build} />)
    expect(build).not.toHaveBeenCalled()
    const trigger = screen.getByRole('button', { name: 'Copy summary' })
    fireEvent.pointerDown(trigger, { button: 0, pointerType: 'mouse' })
    fireEvent.click(await screen.findByRole('menuitem', { name: /As Markdown/ }))
    await waitFor(() => expect(navigator.clipboard.writeText).toHaveBeenCalledWith('**md**'))
    expect(await screen.findByText('Summary copied to the clipboard as Markdown')).toBeInTheDocument()
    fireEvent.pointerDown(trigger, { button: 0, pointerType: 'mouse' })
    fireEvent.click(await screen.findByRole('menuitem', { name: /As plain text/ }))
    await waitFor(() => expect(navigator.clipboard.writeText).toHaveBeenCalledWith('düz'))
  })

  it('kopyalama başarısızsa açıklayıcı hata; satır içi kipte ad satırı ayırt eder', async () => {
    navigator.clipboard.writeText.mockRejectedValue(new Error('denied'))
    document.execCommand = vi.fn(() => false)
    render(<CopySummaryMenu variant="icon" rowLabel="Ana sayfa" build={() => ({ text: 'x', markdown: 'x' })} />)
    const trigger = screen.getByRole('button', { name: /Ana sayfa.*Copy summary/ })
    fireEvent.pointerDown(trigger, { button: 0, pointerType: 'mouse' })
    fireEvent.click(await screen.findByRole('menuitem', { name: /As plain text/ }))
    expect(await screen.findByText(/could not be copied/)).toBeInTheDocument()
  })
})
