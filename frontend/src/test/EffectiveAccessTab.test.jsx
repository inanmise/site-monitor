import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import EffectiveAccessTab from '../components/admin/userlife/EffectiveAccessTab.jsx'

/**
 * Kullanıcı ayrıntısı → "Etkin erişim" (Y2 §11, 2026-12-03). Pinlenenler:
 *  - yükleniyor → iskelet; ilk okuma hatası → hata + "Tekrar dene" (reload); eski veri varken hata → veri kalır;
 *  - OKUNAMAYAN parça "yok" DEĞİL: `grants: null` / `noc_operator_teams: null` "okunamadı" yazar, boş liste "yok" yazar;
 *  - kapsam kartları kaynakları çevirir (bilinmeyen kaynak ham gösterilir), adı okunamayan takım "okunamadı" metniyle;
 *  - paylaşım satırı: kişiye / takımına, süresiz rozet, uygulanmayan / süresi dolmuş işaret;
 *  - genel yönetici / AUDIT / ilk hesap / giriş yapamaz satırları, gizli değer ve SQL Playground metinleri.
 */
const section = (data, extra = {}) => ({ status: data ? 'ok' : 'loading', data, error: null, reload: vi.fn(), ...extra })
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)
const cardByTitle = (title) => screen.getByRole('heading', { name: title }).closest('[data-slot="ud-section"]')

const LONG = 'Dijital Kanallar Uygulama Destek Ekibi (Bireysel İnternet Bankacılığı — Canlı Ortam)'
const full = (extra = {}) => ({
  permissions: { role: 'USER', allowed_actions: 37, sensitive: ['sql_playground.execute'] },
  global_admin: false, global_viewer: false, bootstrap: false, can_sign_in: true,
  view_all: false, view_teams: [{ team_id: 41, team_name: LONG, sources: ['primary', 'leader'] }, { team_id: 7, team_name: null, sources: ['delegated'] }],
  manage_all: false, manage_teams: [],
  grants: [
    { grant_id: 1, owner_team_name: 'Kart Ödeme', level: 'EDIT', via: 'user', expires_at: null, applies: true },
    { grant_id: 2, owner_team_name: null, level: 'VIEW', via: 'team', via_team_name: 'Destek', expires_at: '2026-12-31T20:59:59', applies: false, expired: true },
    { grant_id: 3, owner_team_name: 'Mobil', level: 'DELETE', via: 'team', via_team_name: null, expires_at: '2027-02-01T20:59:59', applies: false, expired: false },
  ],
  noc_operator_teams: [{ team_id: 9, team_name: '7/24 İzleme' }],
  secret_reveal: { all_teams: false, teams: [{ team_id: 41, team_name: LONG }] },
  sql_playground: true,
  ...extra,
})

describe('EffectiveAccessTab — yükleme ve hata', () => {
  it('veri yokken iskelet gösterir', () => {
    render(<EffectiveAccessTab section={section(null)} />)
    expect(slot('ud-skeleton')).toBeTruthy()
    expect(slot('ud-effective-access')).toBeNull()
  })

  it('ilk okuma hatası: hata metni + "Tekrar dene" reload çağırır', () => {
    const s = section(null, { status: 'error', error: 'Sunucu hatası (500).' })
    render(<EffectiveAccessTab section={s} />)
    expect(screen.getByText('Effective access could not be read.')).toBeTruthy()
    expect(screen.getByText('Sunucu hatası (500).')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: /Try again/ }))
    expect(s.reload).toHaveBeenCalledTimes(1)
    expect(slot('ud-effective-access')).toBeNull()
  })

  it('eski veri varken yenileme hatası veriyi silmez', () => {
    render(<EffectiveAccessTab section={section(full(), { status: 'error', error: 'x' })} />)
    expect(slot('ud-effective-access')).toBeTruthy()
    expect(screen.queryByText('Effective access could not be read.')).toBeNull()
  })
})

describe('EffectiveAccessTab — okunamayan parça "yok" değildir', () => {
  it('paylaşımlar ve 7/24 okunamadıysa "okunamadı" yazar, "yok" yazmaz', () => {
    render(<EffectiveAccessTab section={section(full({ grants: null, noc_operator_teams: null }))} />)
    expect(slot('eacc-grants-unreadable').textContent).toBe('Could not be read — it does not mean "none".')
    expect(slot('eacc-grants')).toBeNull()
    expect(screen.queryByText('No share given to this person or their team.')).toBeNull()
    const noc = cardByTitle('24/7 operator')
    expect(noc.textContent).toContain('Could not be read — it does not mean "none".')
    expect(noc.textContent).not.toContain('Not in a 24/7 team.')
    expect(slot('eacc-noc')).toBeNull()
  })

  it('beklenmeyen biçim (dizi değil) de okunamadı sayılır', () => {
    render(<EffectiveAccessTab section={section(full({ grants: { error: 'x' }, noc_operator_teams: 'x' }))} />)
    expect(slot('eacc-grants-unreadable')).toBeTruthy()
    expect(cardByTitle('24/7 operator').textContent).toContain('Could not be read')
  })

  it('boş listeler "yok" yazar', () => {
    render(<EffectiveAccessTab section={section(full({ grants: [], noc_operator_teams: [] }))} />)
    expect(slot('eacc-grants-unreadable')).toBeNull()
    expect(screen.getByText('No share given to this person or their team.')).toBeTruthy()
    expect(screen.getByText('Not in a 24/7 team.')).toBeTruthy()
  })
})

describe('EffectiveAccessTab — içerik', () => {
  it('rol, hassas izin, kapsam kaynakları, paylaşım satırları, 7/24, gizli değer, SQL', () => {
    render(<EffectiveAccessTab section={section(full())} />)
    expect(slot('eacc-role').textContent).toContain('USER')
    expect(slot('eacc-role').textContent).toContain('37 allowed actions in the role matrix.')
    expect(slot('eacc-sensitive').textContent).toContain('sql_playground.execute')
    expect(slot('eacc-global')).toBeNull()
    expect(slot('eacc-audit')).toBeNull()

    const view = slot('eacc-view')
    expect(view.textContent).toContain(LONG)
    expect(view.textContent).toContain('primary team')
    expect(view.textContent).toContain('leader')
    // Bilinmeyen kaynak kodu ham gösterilir (çeviri anahtarı değil), adı okunamayan takım metinle.
    expect(view.textContent).toContain('delegated')
    expect(view.textContent).not.toContain('eacc.src.')
    expect(view.textContent).toContain('Team whose name could not be read')
    expect(slot('eacc-manage').textContent).toBe('No team.')

    const rows = [...slot('eacc-grants').querySelectorAll('li')]
    expect(rows).toHaveLength(3)
    expect(rows[0]).toHaveAttribute('data-applies', 'true')
    expect(rows[0].textContent).toContain('Kart Ödeme')
    expect(rows[0].textContent).toContain('Edit')
    expect(rows[0].textContent).toContain('to the person')
    expect(rows[0].textContent).toContain('No end date')
    expect(rows[0].textContent).not.toContain('expired')
    expect(rows[1]).toHaveAttribute('data-applies', 'false')
    expect(rows[1].textContent).toContain('Team whose name could not be read')
    expect(rows[1].textContent).toContain('through the team: Destek')
    expect(rows[1].textContent).toContain('Ends: 31.12.2026')
    expect(rows[1].textContent).toContain('expired')
    expect(rows[2].textContent).toContain('through the team: Team whose name could not be read')
    expect(rows[2].textContent).toContain('not applied')

    expect(slot('eacc-noc').textContent).toContain('7/24 İzleme')
    expect(slot('eacc-reveal').textContent).toBe('Can see the secret values of these teams:')
    expect(cardByTitle('Secret reveal').textContent).toContain(LONG)
    expect(slot('eacc-sql').textContent).toBe('Can run it.')
  })

  it('genel yönetici ve tüm takımlar; AUDIT satırı genel yöneticide gösterilmez', () => {
    render(<EffectiveAccessTab section={section(full({
      permissions: { role: 'ADMIN', allowed_actions: 120 }, global_admin: true, global_viewer: true, bootstrap: true,
      view_all: true, manage_all: true, secret_reveal: { all_teams: true }, sql_playground: false,
    }))} />)
    expect(slot('eacc-global').textContent).toBe('Global administrator — sees and manages every team.')
    expect(slot('eacc-audit')).toBeNull()
    expect(slot('eacc-bootstrap')).toBeTruthy()
    expect(slot('eacc-sensitive')).toBeNull()
    expect(slot('eacc-view')).toHaveAttribute('data-all', 'true')
    expect(slot('eacc-manage')).toHaveAttribute('data-all', 'true')
    expect(slot('eacc-reveal').textContent).toBe('Can see the synthetic monitoring secret values of every team.')
    expect(slot('eacc-sql').textContent).toBe('Cannot run it.')
  })

  it('AUDIT (genel okuma), giriş yapamaz hesap, gizli değer yok; rol bilinmiyorsa "—"', () => {
    render(<EffectiveAccessTab section={section(full({
      permissions: {}, global_viewer: true, can_sign_in: false, secret_reveal: null, sql_playground: false,
    }))} />)
    expect(slot('eacc-audit').textContent).toBe('Organisation-wide read (AUDIT).')
    expect(screen.getByText('Account inactive — cannot sign in; the items below do not apply.')).toBeTruthy()
    expect(within(slot('eacc-role')).getByText('—')).toBeTruthy()
    expect(slot('eacc-role').textContent).toContain('0 allowed actions in the role matrix.')
    expect(slot('eacc-reveal').textContent).toBe('Cannot see secret values.')
  })
})
