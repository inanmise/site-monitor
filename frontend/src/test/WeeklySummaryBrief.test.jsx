import { describe, it, expect } from 'vitest'
import { render } from './test-utils.jsx'
import WeeklySummaryBrief from '../components/WeeklySummaryBrief.jsx'

const t = (key, ...a) => {
  const m = {
    'wr.sumScore': 'Skor', 'wr.sumActions': 'Aksiyonlar', 'wr.sumLookahead': 'Önümüzdeki 30 Gün',
    'wr.sumNoRecords': 'Kayıt yok', 'wr.sumTypeCert': 'Sertifika', 'wr.sumTypeDomain': 'Domain',
    'wr.sumDaysLeft': `${a[0]} gün`, 'wr.sumHasAlarm': 'Açık alarm', 'wr.sumTier': `Kademe ${a[0]}`,
  }
  return m[key] ?? key
}

const sel = (slot) => `[data-slot="${slot}"]`

// Backend snake_case (SNAKE_CASE) — bileşen bu formatı okumalı.
const summary = {
  manager_text: { tr: 'TR paragraf metni.', en: 'EN paragraph text.' },
  score: { value: 74, delta: 6, band: 'amber' },
  actions: [
    { name: 't1a.com', type: 'cert', tier: 1, days_left: 10, has_open_alarm: true },
    { name: 'reg.com', type: 'domain', tier: 2, days_left: 5, has_open_alarm: false },
  ],
  lookahead: [],
}

describe('WeeklySummaryBrief', () => {
  it('summary yoksa hiçbir şey render etmez (eski rapor gizli)', () => {
    const { container } = render(<WeeklySummaryBrief kpis={{ summary: null }} t={t} lang="tr" />)
    expect(container.querySelector(sel('wr-sum'))).toBeNull()
  })

  it('paragraf + skor + dairesel gösterge + aksiyon satırları (kademe/tip/gün/alarm)', () => {
    const { container, getByText } = render(<WeeklySummaryBrief kpis={{ summary }} t={t} lang="tr" />)
    expect(getByText('TR paragraf metni.')).toBeTruthy()
    expect(getByText('74')).toBeTruthy()
    expect(container.querySelector('svg.wr-gauge')).toBeTruthy()
    expect(container.querySelectorAll(sel('wr-sum-row')).length).toBe(2)
    expect(container.querySelector(`${sel('wr-sum-row')}[data-tier="1"]`)).toBeTruthy()
    expect(getByText('Sertifika')).toBeTruthy()
    expect(getByText('10 gün')).toBeTruthy()
    expect(container.querySelector(sel('wr-sum-alarm'))).toBeTruthy()      // açık-alarm işareti
    expect(container.querySelector(`${sel('wr-sum-delta')}[data-dir="up"]`)).toBeTruthy()  // skor arttı
  })

  it('P13: kademe yalnız renkle değil METİN rozetiyle; açık alarm metinli', () => {
    const { container } = render(<WeeklySummaryBrief kpis={{ summary }} t={t} lang="tr" />)
    const tiers = [...container.querySelectorAll(sel('wr-sum-tier'))].map((el) => el.textContent.trim())
    expect(tiers).toEqual(['Kademe 1', 'Kademe 2'])
    expect(container.querySelector(sel('wr-sum-alarm')).textContent).toContain('Açık alarm')
  })

  it('P13: geçersiz kademe rozet çizmez (uydurma kademe yok)', () => {
    const odd = { ...summary, actions: [{ name: 'x.com', type: 'cert', tier: 9, days_left: 3, has_open_alarm: false }] }
    const { container } = render(<WeeklySummaryBrief kpis={{ summary: odd }} t={t} lang="tr" />)
    expect(container.querySelector(sel('wr-sum-tier'))).toBeNull()
    expect(container.querySelector(sel('wr-sum-row')).hasAttribute('data-tier')).toBe(false)
  })

  it('P13: uzun ad KESİLMEZ (truncate / nowrap yok, sarar)', () => {
    const long = 'cok-uzun-bir-alt-alan-adi.kurumsal-bolum.ornek-sirket-adi-ile-devam-eden.com.tr'
    const s = { ...summary, actions: [{ name: long, type: 'domain', tier: 1, days_left: 2, has_open_alarm: true }] }
    const { container, getByText } = render(<WeeklySummaryBrief kpis={{ summary: s }} t={t} lang="tr" />)
    const name = getByText(long)
    expect(name.getAttribute('data-slot')).toBe('wr-sum-name')
    expect(name.className).not.toMatch(/truncate|whitespace-nowrap|text-ellipsis/)
    expect(name.className).toContain('[overflow-wrap:anywhere]')
    expect(container.querySelector('[title]')).toBeNull()   // tam ad title'a saklanmaz, görünür
  })

  it('EN dilinde EN paragrafı seçilir', () => {
    const { getByText } = render(<WeeklySummaryBrief kpis={{ summary }} t={t} lang="en" />)
    expect(getByText('EN paragraph text.')).toBeTruthy()
  })

  it('lookahead boş → "Önümüzdeki 30 Gün" kolonu hiç render edilmez (Kayıt yok göstermez)', () => {
    const { queryByText, container } = render(<WeeklySummaryBrief kpis={{ summary }} t={t} lang="tr" />)
    expect(container.querySelectorAll(sel('wr-sum-col')).length).toBe(1)   // yalnız Aksiyonlar kolonu
    expect(queryByText('Kayıt yok')).toBeNull()
    expect(queryByText('Önümüzdeki 30 Gün')).toBeNull()
  })

  it('aksiyon yok → "Kayıt yok" yazar (boş liste kayıt-yok, sessiz değil)', () => {
    const { getByText, container } = render(<WeeklySummaryBrief kpis={{ summary: { ...summary, actions: [] } }} t={t} lang="tr" />)
    expect(getByText('Kayıt yok')).toBeTruthy()
    expect(container.querySelector(sel('wr-sum-empty'))).toBeTruthy()
  })

  it('lookahead dolu → "Önümüzdeki 30 Gün" kolonu + satırlar render edilir', () => {
    const withLook = { ...summary, lookahead: [{ name: 'soon.com', type: 'cert', tier: 3, days_left: 20, has_open_alarm: false }] }
    const { container, getByText } = render(<WeeklySummaryBrief kpis={{ summary: withLook }} t={t} lang="tr" />)
    expect(container.querySelectorAll(sel('wr-sum-col')).length).toBe(2)
    expect(getByText('soon.com')).toBeTruthy()
    expect(getByText('Önümüzdeki 30 Gün')).toBeTruthy()
  })

  it('band → skor rengi (amber token) + data-band', () => {
    const { container } = render(<WeeklySummaryBrief kpis={{ summary }} t={t} lang="tr" />)
    expect(container.querySelector(sel('wr-sum-score-num')).getAttribute('style')).toContain('severity-warn')
    expect(container.querySelector(sel('wr-sum-score')).dataset.band).toBe('amber')
  })

  it('skor düştü → aşağı ok; delta 0 / yok → hiç ok yok', () => {
    const down = { ...summary, score: { value: 60, delta: -4, band: 'red' } }
    const { container, rerender } = render(<WeeklySummaryBrief kpis={{ summary: down }} t={t} lang="tr" />)
    expect(container.querySelector(`${sel('wr-sum-delta')}[data-dir="down"]`)).toBeTruthy()
    rerender(<WeeklySummaryBrief kpis={{ summary: { ...summary, score: { value: 60, delta: 0, band: 'red' } } }} t={t} lang="tr" />)
    expect(container.querySelector(sel('wr-sum-delta'))).toBeNull()
  })
})
