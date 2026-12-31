import { describe, it, expect } from 'vitest'
import { movedSummary, reminderCounts } from '../components/admin/TeamDeleteImpactModal.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Takım taşıma bildirimi (2026-10-22, son inceleme FE-8): yalnız kanal / şablon / bakım penceresi olan takım
 * "Taşındı: 0 domain, 0 izleme, 0 kullanıcı" diyordu. Sunucunun saydığı her taşınan şey yazılır, sıfırlar yazılmaz.
 */
const tOf = (dict) => (key, ...args) => String(dict[key] ?? key).replace(/\{(\d+)\}/g, (_, i) => String(args[Number(i)]))

describe('movedSummary', () => {
  it('yalnız belge taşıyan takım: kanal + bakım penceresi yazılır, "0 domain" yazılmaz', () => {
    const msg = movedSummary({ domains: 0, monitors: 0, users: 0, te_channels: 2, te_reports: 7, maintenance_windows: 1 }, tOf(EN))
    expect(msg).toBe('Moved: 2 technical error report channels, 1 maintenance windows')
    expect(msg).not.toMatch(/\b0\b/)
  })

  it('karışık taşıma sıralı; Türkçe metin', () => {
    expect(movedSummary({ domains: 3, monitors: 2, users: 1, contacts: 4, open_alerts: 5 }, tOf(TR)))
      .toBe('Taşındı: 3 sertifika, 2 izleme, 1 kullanıcı, 4 eskalasyon kişisi, 5 açık alarm')
  })

  it('yalnız veritabanı bağlantısı / sorgu şablonu taşıyan takım "taşınacak kayıt yoktu" DEMEZ (O2)', () => {
    expect(movedSummary({ domains: 0, monitors: 0, dbq_connections: 2, dbq_templates: 1 }, tOf(TR)))
      .toBe('Taşındı: 2 veritabanı bağlantısı, 1 sorgu şablonu')
    expect(movedSummary({ dbq_connections: 1 }, tOf(EN))).not.toBe(EN['team.movedNothing'])
  })

  it('İ3 #11: taşınan ve hedefte zaten olduğu için TAŞINMAYAN kılavuzlar yazılır', () => {
    const msg = movedSummary({ team_guides: 2, team_guides_kept: 1 }, tOf(TR))
    expect(msg).toBe('Taşındı: 2 çalışma kılavuzu, 1 çalışma kılavuzu taşınmadı — hedef takımda aynı türün kılavuzu var (bu takım silinirse onlar da silinir)')
  })

  it('hatırlatmalar ve listeleri taşınınca yazılır (2026-12-11)', () => {
    expect(movedSummary({ domains: 0, reminders: 4, reminder_lists: 2 }, tOf(TR)))
      .toBe('Taşındı: 4 hatırlatma, 2 hatırlatma listesi')
  })

  it('kuantum istisnaları ve sorumlusu temizlenenler yazılır (K-D, 2026-12-31)', () => {
    expect(movedSummary({ domains: 0, pqc_exceptions: 3, pqc_exceptions_owner_cleared: 1 }, tOf(TR)))
      .toBe('Taşındı: 3 kuantum istisnası (kabul edilen risk), 1 kuantum istisnasının sorumlusu temizlendi — hedef takımın üyesi değildi, yeni sorumlu atayın')
  })

  it('hiçbir şey taşınmadıysa / yanıt boşsa "taşınacak kayıt yoktu"', () => {
    expect(movedSummary({ domains: 0 }, tOf(EN))).toBe(EN['team.movedNothing'])
    expect(movedSummary(null, tOf(TR))).toBe(TR['team.movedNothing'])
  })

  it('her anahtarın TR ve EN metni var', () => {
    for (const k of ['domains', 'ug_domains', 'monitors', 'users', 'contacts', 'groups', 'te_channels', 'te_templates', 'maintenance_windows',
      'dbq_connections', 'dbq_templates', 'alert_forwards', 'alert_forwards_paused', 'alert_forwards_removed', 'team_guides',
      'team_guides_kept', 'reminders', 'reminder_lists', 'pqc_watch', 'pqc_exceptions', 'pqc_exceptions_owner_cleared', 'open_alerts']) {
      expect(TR[`team.mv.${k}`]).toBeTruthy()
      expect(EN[`team.mv.${k}`]).toBeTruthy()
    }
  })
})

describe('reminderCounts (silme etkisi, 2026-12-11)', () => {
  it('sayı alanlarını okur; eksik / bozuk alan 0, toplam 0 → satır yok', () => {
    expect(reminderCounts({ team: 4, lists: 2 })).toEqual({ items: 4, lists: 2, total: 6 })
    expect(reminderCounts({ reminders: 3 })).toEqual({ items: 3, lists: 0, total: 3 })
    expect(reminderCounts({ count: 'x', lists: -1 })).toEqual({ items: 0, lists: 0, total: 0 })
    expect(reminderCounts(null).total).toBe(0)
    expect(reminderCounts(5).total).toBe(0)
  })
})
