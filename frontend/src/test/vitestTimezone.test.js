import { describe, it, expect } from 'vitest'

// vite.config.js birim testlerini sabit saat diliminde (UTC) koşturur — CI koşucusu ile geliştirici makinesi aynı günü görür.
// Pin kaldırılırsa (TZ boş kalır) bu test düşer; TZ açıkça başka bir dilime ayarlanmışsa yalnız ilk denetim geçerlidir.
describe('birim testi saat dilimi', () => {
  it('TZ verilmediyse UTC kurulur ve Date / Intl onu kullanır', () => {
    expect(process.env.TZ).toBeTruthy()
    if (process.env.TZ !== 'UTC') return
    expect(new Date(2026, 6, 1, 12).getTimezoneOffset()).toBe(0)
    expect(new Date(2026, 0, 1, 12).getTimezoneOffset()).toBe(0)
    expect(['UTC', 'Etc/UTC']).toContain(Intl.DateTimeFormat().resolvedOptions().timeZone)
  })
})
