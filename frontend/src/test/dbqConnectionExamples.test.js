import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { REPO_ROOT } from './helpers/javaTable.js'
import {
  CONNECTION_EXAMPLES, EXAMPLE_FIELD_ORDER, RULES, examplesFor, placeholdersFor, valueFitsRule,
} from '../components/dbquery/connectionExamples.js'
import { parseConnectionString, FILLABLE } from '../components/dbquery/connectionString.js'
import { DB_TYPES, DEFAULT_PORT, ORACLE_TCPS_PORT, ORACLE_MODES, sslModesOf } from '../components/dbquery/connectionModel.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Bağlantı örnekleri (2026-11-05) — örnekler gerçek ayrıştırıcıdan AYNI alanlarla geçer, sunucu kurallarına uyar, parola
 * taşımaz; her örneğin TR + EN başlığı / açıklaması vardır.
 */
describe('bağlantı örnekleri', () => {
  it('her tür en az iki örnek taşır; kimlikler benzersiz', () => {
    const ids = []
    for (const type of DB_TYPES) {
      expect(examplesFor(type).length, type).toBeGreaterThanOrEqual(2)
      for (const ex of examplesFor(type)) ids.push(ex.id)
    }
    expect(new Set(ids).size).toBe(ids.length)
    expect(DB_TYPES).toContain('MYSQL')
  })

  it('her örnek dizesi ayrıştırıcıdan geçer: tür doğru, örneğin alanlarının hepsi aynı değerle dolar, parola yok', () => {
    for (const type of DB_TYPES) {
      for (const ex of examplesFor(type)) {
        const r = parseConnectionString(ex.conn)
        expect(r.ok, `${ex.id}: ${r.error}`).toBe(true)
        expect(r.db_type, ex.id).toBe(type)
        expect(r.hadPassword, ex.id).toBe(false)
        expect(r.notes, ex.id).toEqual([])
        for (const [k, v] of Object.entries(ex.fields)) {
          expect(r.fields[k], `${ex.id}.${k}`).toEqual(v)
        }
        // Dize örnekte gösterilmeyen bir alan doldurmaz (örnek ekranı ile dizenin söylediği aynı)
        for (const k of Object.keys(r.fields)) {
          if (k === 'oracle_mode' && ex.fields.oracle_mode == null) continue
          if (k === 'oracle_tcps' && r.fields[k] === false && ex.fields.oracle_tcps == null) continue
          expect(Object.keys(ex.fields), `${ex.id}: dize "${k}" dolduruyor ama örnekte yok`).toContain(k)
        }
      }
    }
  })

  it('alanlar formun doldurulabilir alanlarından ve gösterim sırasındaki alanlardan oluşur', () => {
    for (const type of DB_TYPES) {
      for (const ex of examplesFor(type)) {
        for (const k of Object.keys(ex.fields)) {
          expect(FILLABLE, `${ex.id}.${k}`).toContain(k)
          expect(EXAMPLE_FIELD_ORDER, `${ex.id}.${k}`).toContain(k)
        }
      }
    }
  })

  it('değerler sunucu kurallarına uyar; kipler / SSL bilinen değerler; varsayılan portlar tutarlı', () => {
    for (const type of DB_TYPES) {
      for (const ex of examplesFor(type)) {
        for (const [k, v] of Object.entries(ex.fields)) expect(valueFitsRule(k, v, type), `${ex.id}.${k}=${v}`).toBe(true)
        expect(ex.fields.host).toMatch(/\.example\.com$/)
        if (ex.fields.ssl_mode) expect(sslModesOf(type), ex.id).toContain(ex.fields.ssl_mode)
        if (ex.fields.oracle_mode) expect(ORACLE_MODES).toContain(ex.fields.oracle_mode)
      }
      expect(examplesFor(type)[0].fields.port, `${type} ilk örnek varsayılan port`).toBe(DEFAULT_PORT[type])
    }
    expect(CONNECTION_EXAMPLES.ORACLE.find((e) => e.fields.oracle_tcps).fields.port).toBe(ORACLE_TCPS_PORT)
    // SQL Server adlandırılmış örnek: kendi portu (sürücü port verilince örnek adını kullanmaz)
    const named = CONNECTION_EXAMPLES.MSSQL.find((e) => e.fields.mssql_instance)
    expect(named.fields.port).not.toBe(DEFAULT_PORT.MSSQL)
    // Kural yardımcısı yanlış değeri reddeder
    expect(valueFitsRule('database_name', 'odeme;drop')).toBe(false)
    expect(valueFitsRule('username', 'a;b')).toBe(false)
    expect(valueFitsRule('port', 70000)).toBe(false)
    expect(valueFitsRule('host', 'https://x')).toBe(false)
    expect(RULES.nameMax).toBe(120)
  })

  it('hata avı D5: kurallar sunucunun KAYIT desenleriyle aynı (DbConnectionProfileService) — örnek adında nokta, sunucu adında _ yok', () => {
    const src = fs.readFileSync(path.join(REPO_ROOT,
      'backend/src/main/java/com/sitemonitor/service/dbquery/DbConnectionProfileService.java'), 'utf8')
    const pattern = (name) => {
      const m = src.match(new RegExp(`\\b${name}\\s*=\\s*Pattern\\.compile\\("([^"]+)"`))
      expect(m, `${name} deseni`).toBeTruthy()
      return m[1].replace(/\\\\/g, '\\')
    }
    const charClass = (re) => re.match(/\[[^\]]+\]/)[0]
    expect(`^${pattern('HOSTNAME')}$`).toBe(RULES.host.source)
    expect(`^${pattern('IPV6')}$`).toBe(RULES.ipv6.source)
    expect(charClass(pattern('DATABASE'))).toBe(charClass(RULES.objectName.source))
    expect(charClass(pattern('INSTANCE'))).toBe(charClass(RULES.instance.source))
    expect(charClass(pattern('MYSQL_DATABASE'))).toBe(charClass(RULES.mysqlDatabase.source))
    const max = (n) => Number(src.match(new RegExp(`\\b${n}\\s*=\\s*(\\d+)`))[1])
    expect(RULES.hostMax).toBe(max('MAX_HOST'))
    expect(RULES.databaseMax).toBe(max('MAX_DATABASE'))
    expect(RULES.instanceMax).toBe(max('MAX_INSTANCE'))
    expect(RULES.usernameMax).toBe(max('MAX_USERNAME'))
    expect(RULES.nameMax).toBe(max('MAX_NAME'))
    const jdbc = fs.readFileSync(path.join(REPO_ROOT,
      'backend/src/main/java/com/sitemonitor/service/dbquery/DbJdbcUrls.java'), 'utf8')
    expect(RULES.mysqlDatabaseMax).toBe(Number(jdbc.match(/\bMYSQL_MAX_DB\s*=\s*(\d+)/)[1]))
    // MySQL veritabanı adında nokta / # yok
    expect(valueFitsRule('database_name', 'odeme.db', 'MYSQL')).toBe(false)
    expect(valueFitsRule('database_name', 'odeme#1', 'MYSQL')).toBe(false)
    expect(valueFitsRule('database_name', 'odeme_db-1', 'MYSQL')).toBe(true)
    expect(valueFitsRule('database_name', 'a'.repeat(65), 'MYSQL')).toBe(false)
    // Sunucunun reddettiği değerleri örnek kapısı da reddeder (gelecekte "SQL.01" / "db_01" örneği eklenirse kapı düşer)
    expect(valueFitsRule('mssql_instance', 'SQL.01')).toBe(false)
    expect(valueFitsRule('mssql_instance', 'SQL_01$')).toBe(true)
    expect(valueFitsRule('host', 'db_01.example.com')).toBe(false)
    expect(valueFitsRule('host', 'db-01.example.com')).toBe(true)
    expect(valueFitsRule('host', '-db.example.com')).toBe(false)
    expect(valueFitsRule('host', 'db..example.com')).toBe(false)
    expect(valueFitsRule('host', 'fe80::1')).toBe(true)
    expect(valueFitsRule('database_name', 'ORCLPDB1.example.com')).toBe(true)
  })

  it('hiçbir örnek parola ya da gerçek alan adı taşımaz', () => {
    const text = JSON.stringify(CONNECTION_EXAMPLES)
    expect(text).not.toMatch(/password|pwd|parola/i)
    for (const type of DB_TYPES) {
      for (const ex of examplesFor(type)) {
        // anahtar=değer parolası, URI kullanıcı:parola@ ve Oracle kullanıcı/parola@ biçimleri yok
        expect(ex.conn, ex.id).not.toMatch(/password=|pwd=|:\/\/[^/@]+:[^/@]+@|thin:[^@/]+\/[^@]+@/i)
      }
    }
  })

  it('yer tutucular türe ve Oracle kipine göre', () => {
    expect(placeholdersFor('POSTGRESQL')).toMatchObject({ host: 'pg-rapor-01.example.com', database_name: 'odeme', username: 'sitemonitor_ro' })
    expect(placeholdersFor('MSSQL')).toMatchObject({ host: 'sql-prod-01.example.com', database_name: 'OdemeDB', mssql_instance: 'SQL01' })
    expect(placeholdersFor('ORACLE', 'SERVICE').database_name).toBe('ORCLPDB1.example.com')
    expect(placeholdersFor('ORACLE', 'SID').database_name).toBe('ORCL')
    expect(placeholdersFor('MYSQL')).toMatchObject({ host: 'mysql-rapor-01.example.com', database_name: 'odeme', username: 'sitemonitor_ro' })
    expect(placeholdersFor('X')).toEqual({})
  })

  it('her örneğin TR + EN başlığı ve açıklaması var', () => {
    for (const type of DB_TYPES) {
      for (const ex of examplesFor(type)) {
        for (const dict of [TR, EN]) {
          expect(dict[`dbq.conn.ex.${ex.id}.title`], `${ex.id} başlık`).toBeTruthy()
          expect(dict[`dbq.conn.ex.${ex.id}.note`], `${ex.id} açıklama`).toBeTruthy()
        }
      }
    }
  })
})
