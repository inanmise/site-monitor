import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import {
  COMMENT_MAX, MAX_COMMENTS, MAX_MESSAGE_TEMPLATES, MAX_SHARE_RECIPIENTS, MAX_TASK_CONTACTS, MESSAGE_TEMPLATE_MAX,
  SHARE_KINDS, SHARE_MESSAGE_MAX, SHARE_REPEAT_MINUTES, SHARE_SEARCH_MAX, SHARE_SKIP_REASONS, SHARE_SOURCES, SHARES_PER_HOUR,
} from '../components/oncallroutine/share/shareModel.js'
import { ME } from '../components/oncallroutine/share/ProblemAssignee.jsx'
import {
  MESSAGE_TEMPLATE_MAX_CHARS, MESSAGE_TEMPLATES_MAX, TASK_CONTACTS_MAX,
} from '../components/oncallroutine/templateEditorModel.js'

/**
 * Nöbet Rutinleri "Kişiye bildir" — SUNUCU SÖZLEŞMESİ (2026-12-02). Ön yüzün listeleri ve sınırları Java'daki tek kaynakla
 * (OnCallRoutineCodes, OnCallRoutineShareController) eşit olmalı; her atlanma nedeninin ve kaynak türünün TR + EN metni
 * vardır, yetim neden metni yoktur. "Kendime ata" değeri sunucunun çözdüğü değerle aynıdır.
 */

const CODES_SRC = readJavaMain('service/oncallroutine/OnCallRoutineCodes.java')
const CONTROLLER_SRC = readJavaMain('controller/OnCallRoutineShareController.java')

function javaList(src, name) {
  const m = new RegExp(`(?<![A-Za-z0-9_])${name}\\s*=\\s*List\\.of\\(([^;]*)\\);`).exec(src)
  if (!m) throw new Error(`${name} = List.of(…) Java kaynağında yok`)
  const out = [...m[1].matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((x) => x[1])
  if (!out.length) throw new Error(`${name} boş okundu`)
  return out
}

function javaInt(src, name) {
  const m = new RegExp(`(?<![A-Za-z0-9_])${name}\\s*=\\s*(\\d+)\\s*;`).exec(src)
  if (!m) throw new Error(`${name} = <sayı>; Java kaynağında yok`)
  return Number(m[1])
}

describe('kişiye bildir — sunucu sözleşmesi', () => {
  it('atlanma nedenleri, kaynak türleri ve gönderim türleri Java ile aynı sırada', () => {
    expect([...SHARE_SKIP_REASONS]).toEqual(javaList(CODES_SRC, 'SHARE_SKIP_REASONS'))
    expect([...SHARE_SOURCES]).toEqual(javaList(CODES_SRC, 'SHARE_SOURCES'))
    expect([...SHARE_KINDS]).toEqual(javaList(CODES_SRC, 'SHARE_KINDS'))
  })

  it('sınırlar Java sabitleriyle aynı', () => {
    expect(MAX_SHARE_RECIPIENTS).toBe(javaInt(CODES_SRC, 'MAX_SHARE_RECIPIENTS'))
    expect(SHARE_MESSAGE_MAX).toBe(javaInt(CODES_SRC, 'SHARE_MESSAGE_MAX'))
    expect(SHARES_PER_HOUR).toBe(javaInt(CODES_SRC, 'SHARES_PER_HOUR'))
    expect(COMMENT_MAX).toBe(javaInt(CODES_SRC, 'COMMENT_MAX'))
    expect(MAX_COMMENTS).toBe(javaInt(CODES_SRC, 'MAX_COMMENTS'))
    expect(MAX_TASK_CONTACTS).toBe(javaInt(CODES_SRC, 'MAX_TASK_CONTACTS'))
    expect(MAX_MESSAGE_TEMPLATES).toBe(javaInt(CODES_SRC, 'MAX_MESSAGE_TEMPLATES'))
    expect(MESSAGE_TEMPLATE_MAX).toBe(javaInt(CODES_SRC, 'MESSAGE_TEMPLATE_MAX'))
    expect(SHARE_SEARCH_MAX).toBe(javaInt(CODES_SRC, 'SHARE_SEARCH_MAX'))
    const repeat = /SHARE_REPEAT\s*=\s*Duration\.ofMinutes\((\d+)\)/.exec(CODES_SRC)
    expect(repeat, 'SHARE_REPEAT = Duration.ofMinutes(n)').not.toBeNull()
    expect(SHARE_REPEAT_MINUTES).toBe(Number(repeat[1]))
    // Şablon düzenleyici ve ayarlar aynı sınırları kullanır
    expect(TASK_CONTACTS_MAX).toBe(MAX_TASK_CONTACTS)
    expect(MESSAGE_TEMPLATES_MAX).toBe(MAX_MESSAGE_TEMPLATES)
    expect(MESSAGE_TEMPLATE_MAX_CHARS).toBe(MESSAGE_TEMPLATE_MAX)
  })

  it('"Kendime ata" değeri sunucunun çözdüğü değer', () => {
    const m = /\bME\s*=\s*"([^"]+)"/.exec(CONTROLLER_SRC)
    expect(m, 'OnCallRoutineShareController.ME').not.toBeNull()
    expect(ME).toBe(m[1])
  })

  it('her atlanma nedeninin ve kaynak türünün TR + EN metni var; yetim neden metni yok', () => {
    for (const dict of [TR, EN]) {
      for (const code of [...SHARE_SKIP_REASONS, 'unknown']) {
        expect(dict[`or.share.reason.${code}`], `or.share.reason.${code}`).toEqual(expect.any(String))
        expect(dict[`or.share.reason.${code}`].trim()).not.toBe('')
      }
      for (const src of SHARE_SOURCES) expect(dict[`or.share.src.${src}`], `or.share.src.${src}`).toEqual(expect.any(String))
      const reasonKeys = Object.keys(dict).filter((k) => k.startsWith('or.share.reason.')).map((k) => k.slice('or.share.reason.'.length))
      expect(reasonKeys.sort()).toEqual([...SHARE_SKIP_REASONS, 'unknown'].sort())
      const srcKeys = Object.keys(dict).filter((k) => k.startsWith('or.share.src.')).map((k) => k.slice('or.share.src.'.length))
      expect(srcKeys.sort()).toEqual([...SHARE_SOURCES].sort())
    }
  })

  it('her bildirim tetiğinin günlük ve push etiketi var', () => {
    const triggers = [...CODES_SRC.matchAll(/TRIGGER_[A-Z_]+\s*=\s*"(ONCALL_ROUTINE_(?:SHARE|PROBLEM)[A-Z_]*)"/g)].map((m) => m[1])
    expect(triggers).toHaveLength(5)
    for (const dict of [TR, EN]) {
      for (const tr of triggers) {
        expect(dict[`logtrig.${tr}`], `logtrig.${tr}`).toEqual(expect.any(String))
        expect(dict[`userpush.trigger.${tr}`], `userpush.trigger.${tr}`).toEqual(expect.any(String))
      }
    }
  })
})
