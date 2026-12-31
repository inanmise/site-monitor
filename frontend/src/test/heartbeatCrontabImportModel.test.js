import { describe, it, expect } from 'vitest'
import {
  CRONTAB_MAX_BYTES, CRONTAB_MAX_LINES, SUGGEST_NAME_MAX, ENV_NAME_MAX, SKIP_REASONS, WARN_CODES, RUN_STATUSES,
  tokenize, isEnvLine, wrapBlocker, suggestName, uniqueName, parseCrontab, duplicateNames, envNameFor, wrapLine,
  wrappedOutput, rowQuickForm, retryKeys, envAssignment, isIstanbulZone, pipelineRisk, ISTANBUL_ZONES,
} from '../components/heartbeat/quick/crontabImportModel.js'

/** Nabız "crontab'dan içe aktar" saf kuralları (H1, 2026-12-25). */
describe('crontab — belirteç ve satır türleri', () => {
  it('belirteçler konumlarıyla (boşluk + sekme)', () => {
    expect(tokenize('0  2\t* * * /x.sh -a')).toEqual([
      { text: '0', start: 0, end: 1 }, { text: '2', start: 3, end: 4 }, { text: '*', start: 5, end: 6 },
      { text: '*', start: 7, end: 8 }, { text: '*', start: 9, end: 10 }, { text: '/x.sh', start: 11, end: 16 }, { text: '-a', start: 17, end: 19 },
    ])
    expect(tokenize('a b c d', 2).map((t) => t.text)).toEqual(['a', 'b'])
  })
  it('ortam satırları', () => {
    for (const l of ['MAILTO=a@b', 'PATH = /usr/bin', '  SHELL=/bin/bash', 'CRON_TZ=Europe/Istanbul']) expect(isEnvLine(l), l).toBe(true)
    for (const l of ['0 2 * * * x=1', '*/5 * * * * cmd', '@daily FOO=1 cmd', '', '1A=b']) expect(isEnvLine(l), l).toBe(false)
  })
})

describe('crontab — çözümleme doğruluk tablosu', () => {
  const text = [
    '# yedekler',
    'MAILTO=ops@example.com',
    '',
    '0 2 * * * /opt/backup/backup.sh --full >> /var/log/b.log 2>&1',
    '*/15 * * * * cd /srv/app && /usr/bin/python3 sync.py',
    '@daily /usr/local/bin/rotate-logs',
    '@midnight /bin/cleanup.sh',
    '@reboot /opt/start.sh',
    '@every5m /x',
    '0 2 * *',
    '0 2 * * *',
    '0 0 30 2 * /never.sh',
    '61 * * * * /bad.sh',
    '0 9 13 * 5 /friday13.sh',
    '0 3 * * * echo "%Y" > /tmp/x',
    '0 4 * * * /long.sh &',
    '0 5 * * * /c.sh # yorum',
    '0 0 L * * /last-day.sh',
  ].join('\r\n')
  const r = parseCrontab(text)

  it('atlananlar nedenleriyle, yorum / ortam satırları sayılır', () => {
    expect(r.error).toBeUndefined()
    expect(r.comments).toBe(1)
    expect(r.env).toBe(1)
    expect(r.skipped.map((s) => [s.lineNo, s.reason])).toEqual([
      [8, 'REBOOT'], [9, 'MACRO_UNKNOWN'], [10, 'FIELDS'], [11, 'NO_COMMAND'], [12, 'NEVER_RUNS'], [13, 'CRON_INVALID'],
    ])
    for (const s of r.skipped) expect(SKIP_REASONS).toContain(s.reason)
  })
  it('satırlar: ifade, komut, ad önerisi ve tolerans', () => {
    const by = Object.fromEntries(r.rows.map((x) => [x.lineNo, x]))
    expect(by[4]).toMatchObject({ key: 'l4', expr: '0 2 * * *', command: '/opt/backup/backup.sh --full >> /var/log/b.log 2>&1', name: 'backup.sh', graceMinutes: 60, include: true, warnings: [] })
    expect(by[5]).toMatchObject({ expr: '*/15 * * * *', name: 'sync.py', graceMinutes: 3 })
    expect(by[6]).toMatchObject({ expr: '@daily', name: 'rotate-logs' })
    expect(by[7]).toMatchObject({ expr: '0 0 * * *', name: 'cleanup.sh' })
    expect(by[14].warnings).toContain('DOM_DOW_AND')
    expect(by[15].warnings).toContain('NO_WRAP_PERCENT')
    expect(by[16].warnings).toContain('NO_WRAP_BACKGROUND')
    expect(by[17].warnings).toContain('NO_WRAP_COMMENT')
    expect(by[18].warnings).toContain('UNVERIFIED')
    for (const row of r.rows) for (const w of row.warnings) expect(WARN_CODES).toContain(w)
    // CRLF satır sonu satıra girmez
    expect(by[4].line.endsWith('\r')).toBe(false)
  })
  it('sistem crontab biçimi: 6. belirteç kullanıcı', () => {
    const s = parseCrontab('0 1 * * * root /usr/sbin/logrotate /etc/logrotate.conf\n@hourly www-data\n', { system: true })
    expect(s.rows[0]).toMatchObject({ user: 'root', command: '/usr/sbin/logrotate /etc/logrotate.conf', name: 'logrotate' })
    expect(s.skipped).toEqual([{ lineNo: 2, line: '@hourly www-data', reason: 'NO_COMMAND' }])
    expect(parseCrontab('@hourly\n', { system: true }).skipped[0].reason).toBe('NO_USER')
  })
  it('boş girdi / sınırlar', () => {
    expect(parseCrontab('').error).toBe('EMPTY')
    expect(parseCrontab('# yalnız yorum\nA=1\n').error).toBe('EMPTY')
    expect(parseCrontab('x'.repeat(CRONTAB_MAX_BYTES + 1)).error).toBe('TOO_LARGE')
    // çok baytlı karakterler bayt olarak sayılır
    expect(parseCrontab('ğ'.repeat(CRONTAB_MAX_BYTES / 2 + 1)).error).toBe('TOO_LARGE')
    expect(parseCrontab(Array.from({ length: CRONTAB_MAX_LINES + 1 }, () => '# a').join('\n')).error).toBe('TOO_MANY_LINES')
    // sondaki satır sonu satır sayısına girmez
    expect(parseCrontab(`${Array.from({ length: CRONTAB_MAX_LINES }, () => '# a').join('\n')}\n`).error).toBe('EMPTY')
  })
  it('düşmanca girdi doğrusal sürede biter', () => {
    const hostile = [
      `0 2 * * * ${'"'.repeat(20000)}`,
      `0 2 * * * ${'\\'.repeat(20000)}`,
      `${' '.repeat(20000)}0`,
      `0 2 * * * ${'a '.repeat(10000)}`,
    ].join('\n')
    const t0 = Date.now()
    const out = parseCrontab(hostile.slice(0, CRONTAB_MAX_BYTES - 10))
    expect(Date.now() - t0).toBeLessThan(2000)
    expect(out.error).toBeUndefined()
  })
})

describe('crontab — ad önerisi ve tekillik', () => {
  it.each([
    ['/opt/x/backup.sh', 'backup.sh'],
    ['sudo -u app nice -n 10 /usr/bin/python3 /srv/jobs/report.py --daily', 'report.py'],
    ['cd /srv && ./run.sh', 'run.sh'],
    ['FOO=1 BAR=2 /bin/job', 'job'],
    ['timeout 300 flock /tmp/l /usr/local/bin/sync-data', 'sync-data'],
    ['"/opt/my app/x.sh"', 'x.sh'],
    ['bash -c "cd /srv/app && ./nightly.sh >> /var/log/n.log 2>&1"', 'nightly.sh'],
    ['su -c "/opt/x/job.sh" app', 'job.sh'],
    ['bash -c', 'bash -c'],
    ['', 'cron'],
  ])('%s → %s', (cmd, name) => {
    expect(suggestName(cmd)).toBe(name)
  })
  it('öneri denetim karakteri içermez ve sınırı aşmaz', () => {
    const n = suggestName(`/x/${'a'.repeat(500)}\u0007`)
    expect(n.length).toBeLessThanOrEqual(SUGGEST_NAME_MAX)
    // eslint-disable-next-line no-control-regex
    expect(/[\u0000-\u001f]/.test(n)).toBe(false)
  })
  it('sunucu adları ve diğer satırlara karşı " (2)" … eklenir', () => {
    const taken = new Set(['backup.sh'])
    expect(uniqueName('backup.sh', taken)).toBe('backup.sh (2)')
    expect(uniqueName('Backup.sh', taken)).toBe('Backup.sh (3)')
    expect(uniqueName('x', taken)).toBe('x')
    // uzun ad ekle birlikte sınıra sığar
    const long = 'a'.repeat(SUGGEST_NAME_MAX)
    const t2 = new Set([long.toLowerCase()])
    const u = uniqueName(long, t2)
    expect(u.endsWith(' (2)')).toBe(true)
    expect(u.length).toBeLessThanOrEqual(SUGGEST_NAME_MAX)
  })
  it('çözümleme: aynı script iki kez ve sunucuda var olan ad', () => {
    const r = parseCrontab('0 1 * * * /a/backup.sh\n0 2 * * * /b/backup.sh\n', { existingNames: ['BACKUP.SH'] })
    expect(r.rows.map((x) => x.name)).toEqual(['backup.sh (2)', 'backup.sh (3)'])
  })
  it('önizlemede çakışma denetimi (yalnız seçili satırlar)', () => {
    const rows = [
      { key: 'a', name: 'X', include: true },
      { key: 'b', name: ' x ', include: true },
      { key: 'c', name: 'srv', include: true },
      { key: 'd', name: 'X', include: false },
    ]
    expect(duplicateNames(rows, ['SRV'])).toEqual({ a: 'duplicate', b: 'duplicate', c: 'exists' })
  })
})

describe('crontab — ortam değişkeni ve sarılmış satır', () => {
  it('güvenli ortam değişkeni adı (Türkçe harfler ASCII, tekil, sınırlı)', () => {
    const taken = new Set()
    expect(envNameFor('Gece yedeği — şube', taken)).toBe('HB_KEY_GECE_YEDEGI_SUBE')
    expect(envNameFor('gece yedeği şube', taken)).toBe('HB_KEY_GECE_YEDEGI_SUBE_2')
    expect(envNameFor('ıİüÜçÇöÖğĞşŞ', taken)).toBe('HB_KEY_IIUUCCOOGGSS')
    expect(envNameFor('***', taken)).toBe('HB_KEY_JOB')
    expect(envNameFor('a'.repeat(200), new Set()).length).toBe('HB_KEY_'.length + ENV_NAME_MAX)
  })
  it('sarma engelleri', () => {
    expect(wrapBlocker('/x.sh')).toBeNull()
    expect(wrapBlocker('date +\\%F > /tmp/d')).toBeNull()
    expect(wrapBlocker("date +'%F'")).toBe('NO_WRAP_PERCENT')
    expect(wrapBlocker('/x.sh &')).toBe('NO_WRAP_BACKGROUND')
    expect(wrapBlocker('/a && /b')).toBeNull()
    expect(wrapBlocker('/x.sh # not')).toBe('NO_WRAP_COMMENT')
    expect(wrapBlocker('echo "#tag" a#b')).toBeNull()
    expect(wrapBlocker("echo '# x'")).toBeNull()
  })
  it('sarılmış satır: çıkış kodu başlıkta, sıfır değilse /fail, anahtar ortam değişkeninden', () => {
    const w = wrapLine({ line: '0 2 * * * /x.sh', command: '/x.sh' }, { pingUrl: 'https://sm.example.com/api/public/heartbeat/hb_A/', envName: 'HB_KEY_X' })
    expect(w).toBe('0 2 * * * /x.sh; rc=$?; curl -fsS -m 10 --retry 2 -o /dev/null -X POST -H "X-Heartbeat-Key: $HB_KEY_X" '
      + '-H "X-Heartbeat-Exit-Code: $rc" "https://sm.example.com/api/public/heartbeat/hb_A$([ "$rc" -eq 0 ] || echo /fail)"')
  })
  it('sondaki ; atılır, find -exec \\; korunur; adres kabuk için kaçışlanır', () => {
    expect(wrapLine({ line: '0 2 * * * /x.sh;  ', command: '/x.sh;' }, { pingUrl: 'u', envName: 'E' }).startsWith('0 2 * * * /x.sh; rc=$?')).toBe(true)
    expect(wrapLine({ line: '0 2 * * * find /t -exec rm {} \\;', command: 'find /t -exec rm {} \\;' }, { pingUrl: 'u', envName: 'E' })
      .startsWith('0 2 * * * find /t -exec rm {} \\;; rc=$?')).toBe(true)
    expect(wrapLine({ line: 'x', command: 'x' }, { pingUrl: 'https://a/$(id)"`', envName: 'E' })).toContain('"https://a/\\$(id)\\"\\`$(')
    expect(wrapLine({ line: '0 2 * * * a &', command: 'a &' }, { pingUrl: 'u', envName: 'E' })).toBeNull()
  })
  it('sonuç metni: anahtarlar yalnız istenince, sarılamayan satır özgün haliyle + not', () => {
    const created = [
      { row: { line: '0 2 * * * /x.sh', command: '/x.sh', lineNo: 4 }, envName: 'HB_KEY_X', pingUrl: 'https://u/hb_1', key: 'hbk_secret' },
      { row: { line: '0 3 * * * a &', command: 'a &', lineNo: 9 }, envName: 'HB_KEY_A', pingUrl: 'https://u/hb_2', key: 'hbk_two' },
    ]
    const texts = { header: 'Site Monitor nabız', keyPlaceholder: (e) => `${e} anahtarını girin`, noWrap: (n) => `satır ${n} sarılamadı` }
    const off = wrappedOutput(created, { texts })
    expect(off).not.toContain('hbk_secret')
    expect(off).toContain('# HB_KEY_X=HB_KEY_X anahtarını girin')
    expect(off).toContain('# satır 9 sarılamadı\n0 3 * * * a &')
    expect(off.endsWith('\n')).toBe(true)
    const on = wrappedOutput(created, { includeKeys: true, texts })
    expect(on.split('\n')).toContain('HB_KEY_X=hbk_secret')
    // anahtarı olmayan satır (sonucu bilinmeyen) yer tutucu kalır
    expect(wrappedOutput([{ ...created[0], key: null }], { includeKeys: true, texts })).toContain('# HB_KEY_X=')
  })
  it('satır → sihirbaz formu ve yeniden deneme kümesi', () => {
    expect(rowQuickForm({ name: ' n ', expr: '@daily', graceMinutes: 60 }, { teamId: 4, groupName: 'g ', tags: 't' }))
      .toMatchObject({ name: 'n', teamId: '4', groupName: 'g', tags: 't', preset: 'cron', cron: '@daily', graceMinutes: 60, graceTouched: true })
    expect([...RUN_STATUSES]).toEqual(['pending', 'running', 'done', 'rejected', 'unknown', 'skipped'])
    expect(retryKeys({ a: { status: 'done' }, b: { status: 'rejected' }, c: { status: 'unknown' }, d: { status: 'skipped' } })).toEqual(['b', 'd'])
  })
})

/** İnceleme 2026-12-31: CRON_TZ / TZ satırı ve boru hattı / komut dizisi uyarısı. */
describe('crontab — saat dilimi ve boru hattı uyarıları', () => {
  it('ortam ataması: ad + değer, tırnak çifti atılır', () => {
    expect(envAssignment('CRON_TZ=America/New_York')).toEqual({ name: 'CRON_TZ', value: 'America/New_York' })
    expect(envAssignment('  TZ = "Europe/London"  ')).toEqual({ name: 'TZ', value: 'Europe/London' })
    expect(envAssignment("TZ='UTC'")).toEqual({ name: 'TZ', value: 'UTC' })
    expect(envAssignment('CRON_TZ=')).toEqual({ name: 'CRON_TZ', value: '' })
    expect(envAssignment('0 2 * * * x=1')).toBeNull()
    expect(envAssignment('')).toBeNull()
  })
  it('İstanbul eşdeğeri dilimler (büyük / küçük harf, baştaki ":" ) ve boş değer uyarı vermez', () => {
    expect([...ISTANBUL_ZONES]).toEqual(['europe/istanbul', 'turkey', 'asia/istanbul'])
    for (const z of ['Europe/Istanbul', 'TURKEY', 'Asia/Istanbul', ':Europe/Istanbul', '', '  ', null, undefined]) {
      expect(isIstanbulZone(z), String(z)).toBe(true)
    }
    for (const z of ['UTC', 'America/New_York', 'Europe/London', 'Etc/GMT-3', 'Europe/Istanbulx']) expect(isIstanbulZone(z), z).toBe(false)
  })
  it('CRON_TZ farklıysa sonraki satırlar TZ_DIFFERS alır, ilk farklı dilim döner; önceki satırlar etkilenmez', () => {
    const r = parseCrontab([
      '0 1 * * * /before.sh',
      'CRON_TZ=America/New_York',
      '0 2 * * * /a.sh',
      'CRON_TZ=Europe/Istanbul',
      '0 3 * * * /b.sh',
      'TZ=UTC',
      '0 4 * * * /c.sh',
    ].join('\n'))
    const by = Object.fromEntries(r.rows.map((x) => [x.lineNo, x]))
    expect(r.env).toBe(3)
    expect(r.tz).toBe('America/New_York')
    expect(by[1].warnings).not.toContain('TZ_DIFFERS')
    expect(by[3].warnings).toContain('TZ_DIFFERS')
    expect(by[5].warnings).not.toContain('TZ_DIFFERS')
    // CRON_TZ tanımlıyken TZ zamanlamayı değiştirmez (cronie)
    expect(by[7].warnings).not.toContain('TZ_DIFFERS')
  })
  it('CRON_TZ, TZ satırından önce gelir; boş CRON_TZ sıfırlar ve TZ geçerli olur', () => {
    const r1 = parseCrontab('TZ=UTC\nCRON_TZ=Europe/Istanbul\n0 2 * * * /a.sh\n')
    expect(r1.tz).toBeNull()
    expect(r1.rows[0].warnings).not.toContain('TZ_DIFFERS')
    const r2 = parseCrontab('TZ=UTC\nCRON_TZ=Europe/Istanbul\nCRON_TZ=\n0 2 * * * /a.sh\n')
    expect(r2.tz).toBe('UTC')
    expect(r2.rows[0].warnings).toContain('TZ_DIFFERS')
  })
  it('saat dilimi satırı yoksa ya da İstanbul ise tz null, sınır hatalarında da null', () => {
    expect(parseCrontab('0 2 * * * /a.sh\n').tz).toBeNull()
    expect(parseCrontab('CRON_TZ=Turkey\n0 2 * * * /a.sh\n').tz).toBeNull()
    expect(parseCrontab('x'.repeat(CRONTAB_MAX_BYTES + 1)).tz).toBeNull()
    expect(parseCrontab('A=1\n').tz).toBeNull()
  })
  it('boru hattı / komut dizisi doğruluk tablosu', () => {
    const risky = ['a | b', 'a |b', 'a|& b', 'a; b', 'a ;b', 'a && b | c', 'a;b;', 'x=$(c) | y']
    const safe = ['/x.sh', 'a || b', 'a && b', '/x.sh;', '/x.sh;  ;', 'find /t -exec rm {} \\;', 'echo "a|b; c"', "echo 'a | b'",
      'echo $(cmd | x)', 'echo "$(cmd | x)"', 'echo `cmd | x`', 'a \\| b', '']
    for (const c of risky) expect(pipelineRisk(c), c).toBe(true)
    for (const c of safe) expect(pipelineRisk(c), c).toBe(false)
  })
  it('WRAP_PIPELINE yalnız sarılabilen satırda; engelli satırda engel kodu yeter', () => {
    const r = parseCrontab([
      '0 2 * * * /a.sh | logger -t a',
      '0 3 * * * /a.sh; /b.sh',
      '0 4 * * * /a.sh && /b.sh',
      '0 5 * * * /a.sh | x &',
      '0 6 * * * find /t -exec rm {} \\;',
    ].join('\n'))
    const by = Object.fromEntries(r.rows.map((x) => [x.lineNo, x]))
    expect(by[1].warnings).toEqual(['WRAP_PIPELINE'])
    expect(by[2].warnings).toEqual(['WRAP_PIPELINE'])
    expect(by[3].warnings).toEqual([])
    expect(by[4].warnings).toEqual(['NO_WRAP_BACKGROUND'])
    expect(by[5].warnings).toEqual([])
    for (const row of r.rows) for (const w of row.warnings) expect(WARN_CODES).toContain(w)
  })
  it('çok uzun boru hattı / tırnak girdisi doğrusal sürede biter', () => {
    const big = '"' + 'a|;'.repeat(300_000) + '"' + '$('.repeat(100_000) + ' x'
    const t0 = performance.now()
    expect(pipelineRisk(big)).toBe(false)
    expect(performance.now() - t0).toBeLessThan(1500)
  })
})
