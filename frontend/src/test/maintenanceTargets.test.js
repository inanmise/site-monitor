import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  MON_TYPES, MAINTENANCE_TYPES, maintenanceTypeOf, maintenanceTargetOf, alertMaintenanceTarget,
} from '../components/maintenance/maintenanceTargets.js'

// Bakım hedefi TEK KAYNAK (İ1 madde 1, 2026-12-03): Bakım Pencereleri sayfası, izleme kartı / ayrıntı penceresi ve alarm
// penceresinin "Bakıma al" düğmesi aynı tabloyu okur. Anahtar sunucunun alarm anahtarıyla AYNI kolon olmalı — yoksa bakım
// alarmı susturmaz (sessizce "çalışmıyor").

describe('maintenanceTargets', () => {
  it('türler: on iki tür, sıra sabit; her satırda liste ucu ve anahtar işlevi', () => {
    expect(MAINTENANCE_TYPES).toEqual(['http', 'port', 'keyword', 'ping', 'page', 'pagespeed', 'dns', 'domain', 'cert',
      'scripted', 'dbquery', 'heartbeat'])
    for (const [type, fn, key] of MON_TYPES) {
      expect(typeof fn, type).toBe('string')
      expect(typeof key, type).toBe('function')
    }
  })

  it('KAPI: anahtar kolonu sunucunun alarm anahtarı kolonuyla aynı (GlobalSearchService.MONITOR_KINDS)', () => {
    const src = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/GlobalSearchService.java'), 'utf8')
    const rows = [...src.matchAll(/MONITOR_KINDS\.put\("([a-z]+)",\s*new Kind\("[a-z_]+",\s*"([a-z_]+)"/g)]
    expect(rows.length).toBeGreaterThanOrEqual(10)
    for (const [, type, column] of rows) {
      // Ad önce yazılır: adla anahtarlanan türlerde (sentetik, sorgu, nabız) anahtar kolonu adın üzerine yazar.
      const t = maintenanceTargetOf(type, { name: 'Ad', [column]: 'anahtar-' + type })
      expect(t, type).not.toBeNull()
      expect(t.target, `${type} → ${column}`).toBe('anahtar-' + type)
    }
  })

  it('tür adı eşlemesi: büyük/küçük harf, SSL / uptime → cert, bilinmeyen → null', () => {
    expect(maintenanceTypeOf('HTTP')).toBe('http')
    expect(maintenanceTypeOf(' Ping ')).toBe('ping')
    expect(maintenanceTypeOf('SSL')).toBe('cert')
    expect(maintenanceTypeOf('uptime')).toBe('cert')
    expect(maintenanceTypeOf('bilinmeyen')).toBeNull()
    expect(maintenanceTypeOf('')).toBeNull()
    expect(maintenanceTypeOf(null)).toBeNull()
  })

  it('izleme → hedef: ad yoksa hedef; boş anahtar / bilinmeyen tür / nesne olmayan → null; boşluk kırpılır', () => {
    expect(maintenanceTargetOf('http', { url: ' https://a.example.com ', name: ' Ana site ' }))
      .toEqual({ type: 'http', target: 'https://a.example.com', name: 'Ana site' })
    expect(maintenanceTargetOf('port', { host: 'db.local' })).toEqual({ type: 'port', target: 'db.local', name: 'db.local' })
    expect(maintenanceTargetOf('scripted', { name: 'Giriş akışı' })).toEqual({ type: 'scripted', target: 'Giriş akışı', name: 'Giriş akışı' })
    expect(maintenanceTargetOf('http', { url: '   ' })).toBeNull()
    expect(maintenanceTargetOf('http', {})).toBeNull()
    expect(maintenanceTargetOf('nope', { url: 'x' })).toBeNull()
    expect(maintenanceTargetOf('http', null)).toBeNull()
    expect(maintenanceTargetOf('http', 'x')).toBeNull()
  })

  it('alarm → hedef: anahtar alarmın KENDİ domain alanı; tür izleme sayfası türünden', () => {
    expect(alertMaintenanceTarget({ domain: 'https://a.example.com' }, 'http', 'Ana site'))
      .toEqual({ type: 'http', target: 'https://a.example.com', name: 'Ana site' })
    expect(alertMaintenanceTarget({ domain: 'shop.example.com' }, 'uptime')).toEqual({ type: 'cert', target: 'shop.example.com', name: 'shop.example.com' })
    expect(alertMaintenanceTarget({ domain: '' }, 'http', 'x')).toBeNull()
    expect(alertMaintenanceTarget({ domain: 'x' }, null, 'x')).toBeNull()
    expect(alertMaintenanceTarget(null, 'http')).toBeNull()
  })
})
