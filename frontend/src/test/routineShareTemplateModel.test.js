import { describe, it, expect } from 'vitest'
import {
  MESSAGE_TEMPLATE_MAX_CHARS, MESSAGE_TEMPLATES_MAX, TASK_CONTACTS_MAX, contactIdsOf, messageTemplatesOf, normalizeSettings,
  normalizeTask, settingsPatch, taskSummary, toWire, validateSettings, validateTemplate,
} from '../components/oncallroutine/templateEditorModel.js'

/**
 * Kişiye bildir — şablon ve ayar modeli (2026-12-02): görevin "ilgili kişileri" (Z2) ve takımın hazır mesajları (Z7).
 * İki alan da YALNIZ doluyken taşınır (eski şablon / ayar çıktısı bayt bayt aynı kalır); boş satır / tekrar düşer; sınır
 * aşımı sessizce kesilmez, doğrulama hatası olur.
 */
describe('görevin ilgili kişileri', () => {
  it('contactIdsOf: opak kimlik sayıya çevrilmez; boş / tekrar / geçersiz düşer, sıra korunur', () => {
    expect(contactIdsOf({ contact_user_ids: ['u-1', ' ', 'u-1', null, 42, { x: 1 }, 'u-2'] })).toEqual(['u-1', 42, 'u-2'])
    expect(contactIdsOf({})).toEqual([])
  })

  it('normalizeTask / toWire / taskSummary alanı yalnız doluyken taşır', () => {
    const bare = normalizeTask({ id: 't1', title: 'Pano' })
    expect(bare).not.toHaveProperty('contact_user_ids')
    expect(taskSummary(bare)).not.toHaveProperty('contacts')
    const withC = normalizeTask({ id: 't1', title: 'Pano', contact_user_ids: ['u-1', 'u-2'] })
    expect(withC.contact_user_ids).toEqual(['u-1', 'u-2'])
    expect(taskSummary(withC).contacts).toBe(2)
    const wire = toWire({ sections: [{ id: 's1', title: 'Gün', tasks: [bare, withC] }] })
    expect(wire.sections[0].tasks[0]).not.toHaveProperty('contact_user_ids')
    expect(wire.sections[0].tasks[1].contact_user_ids).toEqual(['u-1', 'u-2'])
  })

  it('sınırı aşan liste doğrulamada hata (kesilmez)', () => {
    const ids = Array.from({ length: TASK_CONTACTS_MAX + 1 }, (_, i) => `u-${i}`)
    const tpl = { sections: [{ id: 's1', title: 'Gün', tasks: [{ id: 't1', title: 'Pano', frequency: 'DAILY', contact_user_ids: ids }] }] }
    const errors = validateTemplate(tpl)
    const key = Object.keys(errors).find((k) => k.endsWith('.contact_user_ids'))
    expect(key).toBeTruthy()
    expect(errors[key]).toMatchObject({ k: 'or.tpl.v.contactsMax', a: [TASK_CONTACTS_MAX] })
    const ok = validateTemplate({ sections: [{ ...tpl.sections[0], tasks: [{ ...tpl.sections[0].tasks[0], contact_user_ids: ids.slice(0, TASK_CONTACTS_MAX) }] }] })
    expect(Object.keys(ok).some((k) => k.endsWith('.contact_user_ids'))).toBe(false)
  })
})

describe('takımın hazır mesajları', () => {
  it('messageTemplatesOf: kırpar, boş ve tekrarları atar', () => {
    expect(messageTemplatesOf({ message_templates: [' Bakar mısın? ', '', 'Bakar mısın?', 7, 'Acil'] })).toEqual(['Bakar mısın?', 'Acil'])
    expect(messageTemplatesOf(null)).toEqual([])
  })

  it('normalizeSettings alanı yalnız doluyken taşır; değişmeyen kalıp gövdeye girmez', () => {
    expect(normalizeSettings({})).not.toHaveProperty('message_templates')
    const base = { message_templates: ['Bakar mısın?'] }
    const form = normalizeSettings(base)
    expect(form.message_templates).toEqual(['Bakar mısın?'])
    expect(settingsPatch(base, form)).not.toHaveProperty('message_templates')
  })

  it('değişen kalıp gövdeye girer: boş satır düşer, tümü silinirse boş liste', () => {
    const base = { message_templates: ['Bakar mısın?'] }
    const form = normalizeSettings(base)
    expect(settingsPatch(base, { ...form, message_templates: ['Bakar mısın?', '  ', ' Acil '] }).message_templates)
      .toEqual(['Bakar mısın?', 'Acil'])
    expect(settingsPatch(base, { ...form, message_templates: [] }).message_templates).toEqual([])
  })

  it('doğrulama: en çok 10 kalıp, kalıp başına 120 karakter, tekrar yok; yalnız değiştiyse denetlenir', () => {
    const many = Array.from({ length: MESSAGE_TEMPLATES_MAX + 1 }, (_, i) => `Mesaj ${i}`)
    expect(validateSettings({ message_templates: many }, { message_templates: many })['settings.message_templates'])
      .toMatchObject({ k: 'or.set.v.templatesMax' })
    const long = ['x'.repeat(MESSAGE_TEMPLATE_MAX_CHARS + 1)]
    expect(validateSettings({ message_templates: long }, { message_templates: long })['settings.message_templates'])
      .toMatchObject({ k: 'or.set.v.templateTooLong' })
    const dup = ['Acil', ' Acil ']
    expect(validateSettings({ message_templates: dup }, { message_templates: dup })['settings.message_templates'])
      .toMatchObject({ k: 'or.set.v.templateDuplicate' })
    expect(validateSettings({ message_templates: many }, {})).not.toHaveProperty('settings.message_templates')
  })
})
