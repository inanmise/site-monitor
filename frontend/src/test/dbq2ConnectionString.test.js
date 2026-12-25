import { describe, it, expect } from 'vitest'
import {
  MAX_CONN_STRING, applyConnectionString, applySuggestedType, containsPassword, parseConnectionString,
} from '../components/dbquery/connectionString.js'
import { emptyForm } from '../components/dbquery/connectionModel.js'

// "Bağlantı dizesi yapıştır" (A1, 2026-11-05) — SAF ayrıştırıcının doğruluk tablosu. Kesin kural: parola ASLA `fields`'e
// girmez (yalnız `hadPassword`); açık türlü dize türü belirler, türsüz dizede porttan yalnız ÖNERİ çıkar.

/** [ad, girdi, beklenen (kısmi): { ok, error, db_type, typeSource, fields, hadPassword, notes (kodlar) }] */
const TABLE = [
  ['PG JDBC tam', 'jdbc:postgresql://db.example.com:5432/orders?sslmode=verify-full&user=sm_ro',
    { ok: true, db_type: 'POSTGRESQL', typeSource: 'explicit', hadPassword: false,
      fields: { host: 'db.example.com', port: 5432, database_name: 'orders', ssl_mode: 'verify-full', username: 'sm_ro' } }],
  ['PG JDBC parola sorgu parametresinde', 'jdbc:postgresql://db.example.com/orders?password=s3cret&user=u',
    { ok: true, hadPassword: true, fields: { host: 'db.example.com', database_name: 'orders', username: 'u' } }],
  ['postgres:// kullanıcı + parola', 'postgres://reader:s3cret@pg.local:6543/app?sslmode=require',
    { ok: true, db_type: 'POSTGRESQL', hadPassword: true, fields: { host: 'pg.local', port: 6543, database_name: 'app', username: 'reader', ssl_mode: 'require' } }],
  ['postgresql:// portsuz', 'postgresql://pg.local/app', { ok: true, fields: { host: 'pg.local', database_name: 'app' } }],
  ['PG ssl=true → require', 'jdbc:postgresql://pg.local/app?ssl=true', { ok: true, fields: { ssl_mode: 'require' } }],
  ['PG çoklu sunucu → ilki + ek sunucular (V-A)', 'jdbc:postgresql://h1:5432,h2:5432/db',
    { ok: true, noNotes: ['MULTI_HOST'], fields: { host: 'h1', port: 5432, extra_hosts: 'h2:5432' } }],
  ['PG çoklu sunucu + targetServerType', 'jdbc:postgresql://h1:5432,h2:5433,[::2]:5434/db?targetServerType=preferSecondary',
    { ok: true, notes: [], fields: { host: 'h1', extra_hosts: 'h2:5433, [::2]:5434', pg_target_server_type: 'preferSecondary' } }],
  ['PG libpq target_session_attrs=read-only → okuma kopyası', 'postgresql://h1,h2/db?target_session_attrs=read-only',
    { ok: true, noNotes: ['TARGET_TYPE_IGNORED'], fields: { extra_hosts: 'h2', pg_target_server_type: 'secondary' } }],
  ['PG libpq target_session_attrs=read-write → birincil', 'postgresql://h1,h2/db?target_session_attrs=read-write',
    { ok: true, fields: { pg_target_server_type: 'primary' } }],
  ['PG bilinmeyen hedef türü → yok sayılır + not', 'postgresql://h1,h2/db?target_session_attrs=balanced',
    { ok: true, notes: ['TARGET_TYPE_IGNORED'], noFields: ['pg_target_server_type'], fields: { extra_hosts: 'h2' } }],
  ['PG targetServerType takma adları', 'jdbc:postgresql://h1,h2/db?targetServerType=slave', { ok: true, fields: { pg_target_server_type: 'secondary' } }],
  ['PG targetServerType master', 'jdbc:postgresql://h1/db?targetServerType=master', { ok: true, fields: { pg_target_server_type: 'primary' } }],
  ['PG preferPrimary → desteklenmez + not', 'jdbc:postgresql://h1/db?targetServerType=preferPrimary',
    { ok: true, notes: ['TARGET_TYPE_IGNORED'], noFields: ['pg_target_server_type'] }],
  ['PG 6 sunucu → 4 ek + kısmi not', 'jdbc:postgresql://a1,a2,a3,a4,a5,a6/db',
    { ok: true, notes: ['EXTRA_HOSTS_PARTIAL'], fields: { host: 'a1', extra_hosts: 'a2, a3, a4, a5' } }],
  ['PG bozuk portlu ek sunucu atlanır + not', 'jdbc:postgresql://a1:5432,a2:99999,a3:5433/db',
    { ok: true, notes: ['EXTRA_HOSTS_PARTIAL'], fields: { host: 'a1', extra_hosts: 'a3:5433' } }],
  ['PG IPv6', 'jdbc:postgresql://[::1]:5432/db', { ok: true, fields: { host: '::1', port: 5432 } }],
  ['PG desteklenmeyen sslmode', 'jdbc:postgresql://db/x?sslmode=verify-ca', { ok: true, notes: ['SSL_MODE_IGNORED'], noFields: ['ssl_mode'] }],
  ['PG geçersiz port', 'jdbc:postgresql://db:99999/x', { ok: true, notes: ['PORT_INVALID'], noFields: ['port'], fields: { host: 'db' } }],
  ['PG sunucusuz', 'jdbc:postgresql://', { ok: false, error: 'NO_HOST' }],
  ['MSSQL JDBC tam', 'jdbc:sqlserver://sql01.example.com:1433;databaseName=Sales;encrypt=true;trustServerCertificate=false;user=ro;password=p',
    { ok: true, db_type: 'MSSQL', hadPassword: true,
      fields: { host: 'sql01.example.com', port: 1433, database_name: 'Sales', mssql_encrypt: true, mssql_trust_server_certificate: false, username: 'ro' } }],
  ['MSSQL örnek adı (portsuz → not)', 'jdbc:sqlserver://sql01\\RPT;databaseName=Sales',
    { ok: true, fields: { host: 'sql01', mssql_instance: 'RPT', database_name: 'Sales' }, noFields: ['port'], notes: ['INSTANCE_NEEDS_PORT'] }],
  ['MSSQL örnek adı + kendi portu', 'jdbc:sqlserver://sql01\\RPT:14331;databaseName=Sales',
    { ok: true, fields: { host: 'sql01', mssql_instance: 'RPT', port: 14331 }, noNotes: ['INSTANCE_NEEDS_PORT'] }],
  ['MSSQL instanceName + portNumber', 'jdbc:sqlserver://sql01;instanceName=RPT;portNumber=14331;databaseName=Sales',
    { ok: true, fields: { mssql_instance: 'RPT', port: 14331 }, noNotes: ['INSTANCE_NEEDS_PORT'] }],
  ['MSSQL serverName özelliği', 'jdbc:sqlserver://;serverName=sql02;portNumber=1500;database=Ops', { ok: true, fields: { host: 'sql02', port: 1500, database_name: 'Ops' } }],
  ['MSSQL encrypt strict', 'jdbc:sqlserver://s;encrypt=strict', { ok: true, fields: { mssql_encrypt: true } }],
  ['MSSQL bilinmeyen encrypt', 'jdbc:sqlserver://s;encrypt=maybe', { ok: true, notes: ['ENCRYPT_IGNORED'], noFields: ['mssql_encrypt'] }],
  ['jTDS örnekli (URL portu örneğin portu değil → yazılmaz + not)', 'jdbc:jtds:sqlserver://sql03:1433/Billing;instance=X1;user=a',
    { ok: true, db_type: 'MSSQL', fields: { host: 'sql03', database_name: 'Billing', mssql_instance: 'X1', username: 'a' }, noFields: ['port'],
      notes: ['INSTANCE_NEEDS_PORT'] }],
  ['jTDS örneksiz', 'jdbc:jtds:sqlserver://sql03:1433/Billing;user=a',
    { ok: true, fields: { host: 'sql03', port: 1433, database_name: 'Billing' }, noNotes: ['INSTANCE_NEEDS_PORT'] }],
  ['ADO.NET örnek portsuz', 'Server=sql01.corp\\RAPOR;Database=OdemeDB;User Id=mon_ro',
    { ok: true, db_type: 'MSSQL', fields: { host: 'sql01.corp', mssql_instance: 'RAPOR', database_name: 'OdemeDB', username: 'mon_ro' },
      noFields: ['port'], notes: ['INSTANCE_NEEDS_PORT'] }],
  ['Oracle //servis', 'jdbc:oracle:thin:@//ora-scan.example.com:1521/ORCLPDB1',
    { ok: true, db_type: 'ORACLE', fields: { host: 'ora-scan.example.com', port: 1521, database_name: 'ORCLPDB1', oracle_mode: 'SERVICE' } }],
  ['Oracle SID', 'jdbc:oracle:thin:@ora01:1521:ORCL', { ok: true, fields: { host: 'ora01', port: 1521, database_name: 'ORCL', oracle_mode: 'SID' } }],
  ['Oracle EZConnect (// yok)', 'jdbc:oracle:thin:@ora01:1521/svc', { ok: true, fields: { database_name: 'svc', oracle_mode: 'SERVICE' } }],
  ['Oracle kullanıcı/parola', 'jdbc:oracle:thin:scott/tiger@//ora01:1521/svc', { ok: true, hadPassword: true, fields: { username: 'scott' } }],
  ['Oracle tcps', 'jdbc:oracle:thin:@tcps://ora01:2484/svc', { ok: true, fields: { oracle_tcps: true, port: 2484 } }],
  ['Oracle DESCRIPTION servis + TCPS', 'jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCPS)(HOST=ora-dg.example.com)(PORT=2484))(CONNECT_DATA=(SERVICE_NAME=DGSVC)))',
    { ok: true, db_type: 'ORACLE', fields: { host: 'ora-dg.example.com', port: 2484, oracle_tcps: true, database_name: 'DGSVC', oracle_mode: 'SERVICE' } }],
  ['Oracle DESCRIPTION SID (boşluklu, çok satır)', 'jdbc:oracle:thin:@(DESCRIPTION =\n (ADDRESS = (PROTOCOL = TCP)(HOST = ora02)(PORT = 1521))\n (CONNECT_DATA = (SID = ORA2)))',
    { ok: true, fields: { host: 'ora02', port: 1521, oracle_tcps: false, database_name: 'ORA2', oracle_mode: 'SID' } }],
  ['Oracle DESCRIPTION servissiz', 'jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=ora03)(PORT=1521)))', { ok: true, notes: ['DESCRIPTION_PARTIAL'], noFields: ['database_name'] }],
  ['Oracle DESCRIPTION iki adres (servis → ek sunucu, V-A)', 'jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=a1)(PORT=1521))(ADDRESS=(HOST=a2)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=S)))',
    { ok: true, noNotes: ['MULTI_HOST'], fields: { host: 'a1', extra_hosts: 'a2:1521', oracle_mode: 'SERVICE' } }],
  ['Oracle ADDRESS_LIST FAILOVER', 'jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS_LIST=(FAILOVER=on)(ADDRESS=(PROTOCOL=TCP)(HOST=o1)(PORT=1521))(ADDRESS=(PROTOCOL=TCP)(HOST=o2)(PORT=1522)))(CONNECT_DATA=(SERVICE_NAME=SVC)))',
    { ok: true, fields: { host: 'o1', port: 1521, extra_hosts: 'o2:1522', database_name: 'SVC' } }],
  ['Oracle SID iki adres → ek sunucu yok + not', 'jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=a1)(PORT=1521))(ADDRESS=(HOST=a2)(PORT=1521))(CONNECT_DATA=(SID=X)))',
    { ok: true, notes: ['MULTI_HOST'], noFields: ['extra_hosts'], fields: { host: 'a1', oracle_mode: 'SID' } }],
  ['Oracle TCPS iki adres → ek sunucu yok + not', 'jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCPS)(HOST=a1)(PORT=2484))(ADDRESS=(PROTOCOL=TCPS)(HOST=a2)(PORT=2484))(CONNECT_DATA=(SERVICE_NAME=S)))',
    { ok: true, notes: ['MULTI_HOST'], noFields: ['extra_hosts'], fields: { oracle_tcps: true } }],
  ['Oracle EZConnect Plus çoklu sunucu', 'jdbc:oracle:thin:@//o1:1521,o2:1521/svc', { ok: true, fields: { host: 'o1', extra_hosts: 'o2:1521', database_name: 'svc' } }],
  ['MSSQL Always On (applicationIntent + multiSubnetFailover)', 'jdbc:sqlserver://ag-listener:1433;databaseName=Odeme;applicationIntent=ReadOnly;multiSubnetFailover=true',
    { ok: true, db_type: 'MSSQL', fields: { host: 'ag-listener', mssql_read_only_intent: true, mssql_multi_subnet_failover: true } }],
  ['MSSQL applicationIntent=ReadWrite → kapalı', 'jdbc:sqlserver://s;applicationIntent=ReadWrite;multiSubnetFailover=false',
    { ok: true, fields: { mssql_read_only_intent: false, mssql_multi_subnet_failover: false } }],
  ['MSSQL bilinmeyen applicationIntent yok sayılır', 'jdbc:sqlserver://s;applicationIntent=Sometimes', { ok: true, noFields: ['mssql_read_only_intent'] }],
  ['ADO.NET ApplicationIntent', 'Server=tcp:ag.corp,1433;Database=Ops;ApplicationIntent=ReadOnly;MultiSubnetFailover=True',
    { ok: true, db_type: 'MSSQL', fields: { mssql_read_only_intent: true, mssql_multi_subnet_failover: true } }],
  ['Npgsql çoklu sunucu + Target Session Attributes', 'Host=pg1,pg2:5433;Database=app;Username=ro;Target Session Attributes=standby',
    { ok: true, db_type: 'POSTGRESQL', fields: { host: 'pg1', extra_hosts: 'pg2:5433', pg_target_server_type: 'secondary' } }],
  ['ADO.NET SQL Server', 'Server=tcp:sql04.example.com,1433;Database=Ops;User Id=ro;Password=x;Encrypt=True;TrustServerCertificate=False',
    { ok: true, db_type: 'MSSQL', hadPassword: true,
      fields: { host: 'sql04.example.com', port: 1433, database_name: 'Ops', username: 'ro', mssql_encrypt: true, mssql_trust_server_certificate: false } }],
  ['ADO.NET örnek + virgüllü port', 'Data Source=sql05\\INST,1450;Initial Catalog=Rpt;Integrated Security=SSPI',
    { ok: true, db_type: 'MSSQL', hadPassword: false, fields: { host: 'sql05', mssql_instance: 'INST', port: 1450, database_name: 'Rpt' } }],
  ['Npgsql', 'Host=pg2.example.com;Port=5433;Database=app;Username=ro;SSL Mode=Require',
    { ok: true, db_type: 'POSTGRESQL', fields: { host: 'pg2.example.com', port: 5433, database_name: 'app', username: 'ro', ssl_mode: 'require' } }],
  ['ODP.NET', 'Data Source=ora02:1521/SVC2;User Id=ro;Password=x',
    { ok: true, db_type: 'ORACLE', hadPassword: true, fields: { host: 'ora02', port: 1521, database_name: 'SVC2', oracle_mode: 'SERVICE', username: 'ro' } }],
  ['türsüz 1433 → SQL Server önerisi', 'db.example.com:1433/Sales', { ok: true, db_type: 'MSSQL', typeSource: 'port', fields: { host: 'db.example.com', port: 1433, database_name: 'Sales' } }],
  ['türsüz 5432 → PostgreSQL önerisi', 'db.example.com:5432/orders', { ok: true, db_type: 'POSTGRESQL', typeSource: 'port' }],
  ['türsüz 2484 → Oracle önerisi', 'ora.example.com:2484/svc', { ok: true, db_type: 'ORACLE', typeSource: 'port' }],
  ['türsüz bilinmeyen port', 'db.example.com:9999/x', { ok: true, db_type: null, typeSource: null, fields: { port: 9999 } }],
  ['türsüz portsuz', 'db.example.com/orders', { ok: true, db_type: null, fields: { host: 'db.example.com', database_name: 'orders' } }],
  ['türsüz sorgu parametresi atılır', 'db.example.com:5432/orders?sslmode=require', { ok: true, fields: { database_name: 'orders' } }],
  ['tırnaklı', '"jdbc:postgresql://db:5432/x"', { ok: true, fields: { host: 'db', port: 5432, database_name: 'x' } }],
  ['boş', '   ', { ok: false, error: 'EMPTY' }],
  ['tanınmayan şema', 'mongodb://u:p@h/db', { ok: false, error: 'UNRECOGNIZED', hadPassword: true }],
  ['V-B: MySQL X protokolü tanınmaz', 'mysqlx://db1:33060/x', { ok: false, error: 'UNRECOGNIZED' }],
  ['V-B: jdbc:mysql tam', 'jdbc:mysql://mysql-rapor-01.example.com:3306/odeme?sslMode=VERIFY_IDENTITY&user=sitemonitor_ro',
    { ok: true, db_type: 'MYSQL', typeSource: 'explicit', hadPassword: false,
      fields: { host: 'mysql-rapor-01.example.com', port: 3306, database_name: 'odeme', username: 'sitemonitor_ro', ssl_mode: 'verify-full' } }],
  ['V-B: jdbc:mariadb verify-ca', 'jdbc:mariadb://mariadb-01.example.com:3306/stok?sslMode=verify-ca&user=ro',
    { ok: true, db_type: 'MYSQL', fields: { host: 'mariadb-01.example.com', port: 3306, database_name: 'stok', ssl_mode: 'verify-ca' } }],
  ['V-B: mysql:// kullanıcılı', 'mysql://sitemonitor_ro@mysql-rapor-01.example.com:3306/odeme',
    { ok: true, db_type: 'MYSQL', hadPassword: false, fields: { username: 'sitemonitor_ro', host: 'mysql-rapor-01.example.com', port: 3306, database_name: 'odeme' } }],
  ['V-B: MySQL sslMode=DISABLED → disable', 'jdbc:mysql://db1:3306/x?sslMode=DISABLED', { ok: true, fields: { ssl_mode: 'disable' } }],
  ['V-B: MariaDB sslMode=trust', 'jdbc:mariadb://db1/x?sslMode=trust', { ok: true, fields: { ssl_mode: 'trust' } }],
  ['V-B: MySQL useSSL=false → disable', 'jdbc:mysql://db1/x?useSSL=false', { ok: true, fields: { ssl_mode: 'disable' } }],
  ['V-B: MySQL useSSL + verifyServerCertificate=false → trust', 'jdbc:mysql://db1/x?useSSL=true&verifyServerCertificate=false',
    { ok: true, fields: { ssl_mode: 'trust' } }],
  ['V-B: MySQL PREFERRED desteklenmez + not', 'jdbc:mysql://db1:3306/x?sslMode=PREFERRED',
    { ok: true, notes: ['SSL_MODE_IGNORED'], noFields: ['ssl_mode'] }],
  ['V-B: MySQL çoklu sunucu → ilki + not (ek sunucu yok)', 'jdbc:mysql://db1:3306,db2:3306/x',
    { ok: true, notes: ['MULTI_HOST'], noFields: ['extra_hosts'], fields: { host: 'db1', port: 3306 } }],
  ['V-B: MySQL key=value Port=3306', 'Server=db1;Port=3306;Database=x;Uid=ro;Pwd=abc;SslMode=Required',
    { ok: true, db_type: 'MYSQL', hadPassword: true, fields: { host: 'db1', port: 3306, database_name: 'x', username: 'ro', ssl_mode: 'trust' } }],
  ['V-B: türsüz 3306 → MySQL önerisi', 'db1:3306/x', { ok: true, db_type: 'MYSQL', typeSource: 'port', fields: { host: 'db1', port: 3306, database_name: 'x' } }],
  ['tanınmayan jdbc', 'jdbc:db2:server:50000/x', { ok: false, error: 'UNRECOGNIZED' }],
  ['metin', 'bu bir bağlantı dizesi değil', { ok: false, error: 'UNRECOGNIZED' }],
]

describe('parseConnectionString — doğruluk tablosu', () => {
  for (const [name, input, want] of TABLE) {
    it(name, () => {
      const r = parseConnectionString(input)
      expect(r.ok, JSON.stringify(r)).toBe(want.ok)
      if ('error' in want) expect(r.error).toBe(want.error)
      if ('db_type' in want) expect(r.db_type).toBe(want.db_type)
      if ('typeSource' in want) expect(r.typeSource).toBe(want.typeSource)
      if ('hadPassword' in want) expect(r.hadPassword).toBe(want.hadPassword)
      if (want.fields) expect(r.fields).toMatchObject(want.fields)
      for (const k of want.noFields || []) expect(r.fields, k).not.toHaveProperty(k)
      if (want.notes) expect(r.notes.map((n) => n.code)).toEqual(expect.arrayContaining(want.notes))
      for (const code of want.noNotes || []) expect(r.notes.map((n) => n.code), code).not.toContain(code)
      // Kesin kural: hiçbir alanda parola yok
      expect(Object.keys(r.fields)).not.toContain('password')
      expect(JSON.stringify(r.fields)).not.toMatch(/s3cret|tiger|password=/)
    })
  }

  it('uzunluk sınırı ayrıştırmadan ÖNCE uygulanır', () => {
    const r = parseConnectionString(`jdbc:postgresql://h/${'x'.repeat(MAX_CONN_STRING)}`)
    expect(r).toMatchObject({ ok: false, error: 'TOO_LONG' })
    expect(parseConnectionString(`password=1;${'x'.repeat(MAX_CONN_STRING)}`).hadPassword).toBe(true)
  })

  it('kötü niyetli uzun girdi doğrusal sürede biter (2000 karakter içinde)', () => {
    const t0 = performance.now()
    for (const s of ['thin:' + 'a'.repeat(1990) + '/', '//' + 'a:'.repeat(990) + '@', 'Server=' + '\\'.repeat(1990), '(' + '(HOST='.repeat(330)]) {
      parseConnectionString(s); containsPassword(s)
    }
    expect(performance.now() - t0).toBeLessThan(500)
  })
})

/**
 * Y1 (2026-11-05 bağımsız inceleme): yüzde kodlaması yapılmamış parolada / ? @ : # boşluk olabilir; EZConnect / sqlplus
 * kullanıcı/parola@sunucu biçimi; ADO.NET tırnaklı parolada ;Anahtar= — hiçbirinde parolanın KENDİSİ ya da bir parçası bir
 * alana ya da not değerine düşmez. [ad, girdi, parola, beklenen (kısmi)]
 */
const SECRET_TABLE = [
  ['EZConnect / sqlplus', 'scott/tiger@db1:1521/ORCL', 'tiger',
    { ok: true, db_type: 'ORACLE', typeSource: 'explicit', fields: { username: 'scott', host: 'db1', port: 1521, database_name: 'ORCL', oracle_mode: 'SERVICE' } }],
  ['EZConnect parolada # ve rakam', 'scott/T1ger#2026@ora-prd:1521/FIN', 'T1ger#2026',
    { ok: true, db_type: 'ORACLE', fields: { username: 'scott', host: 'ora-prd', port: 1521, database_name: 'FIN' } }],
  ['EZConnect parolada /', 'scott/ti/ger99@ora01:1521/SVC', 'ti/ger99', { ok: true, fields: { username: 'scott', host: 'ora01', database_name: 'SVC' } }],
  ['PG parolada /', 'postgres://app:se/cret@db1:5432/orders', 'se/cret',
    { ok: true, db_type: 'POSTGRESQL', fields: { username: 'app', host: 'db1', port: 5432, database_name: 'orders' } }],
  ['PG parolada ?', 'postgres://app:abc?def@db1.example.com:5432/orders', 'abc?def',
    { ok: true, fields: { username: 'app', host: 'db1.example.com', port: 5432, database_name: 'orders' } }],
  ['PG parolada @ ve /', 'postgresql://app:p@ss/w0rd@db1.example.com:5432/orders', 'p@ss/w0rd',
    { ok: true, fields: { username: 'app', host: 'db1.example.com', port: 5432, database_name: 'orders' } }],
  ['PG parolada :', 'postgres://app:pa:ss99@db1/orders', 'pa:ss99', { ok: true, fields: { username: 'app', host: 'db1', database_name: 'orders' } }],
  ['PG parolada #', 'postgres://app:pa#ss99@db1/orders', 'pa#ss99', { ok: true, fields: { username: 'app', host: 'db1', database_name: 'orders' } }],
  ['PG parolada %40', 'postgres://app:p%40ss99@db1/orders', 'p%40ss99', { ok: true, fields: { username: 'app', host: 'db1', database_name: 'orders' } }],
  ['PG parolada boşluk', 'postgres://app:pa ss99@db1/orders', 'pa ss99', { ok: true, fields: { username: 'app', host: 'db1', database_name: 'orders' } }],
  ['JDBC PG parolada / ve sorgu', 'jdbc:postgresql://ro:se/cret?x@pg1.example.com:5432/app?sslmode=require', 'se/cret?x',
    { ok: true, fields: { username: 'ro', host: 'pg1.example.com', port: 5432, database_name: 'app', ssl_mode: 'require' } }],
  ['Oracle thin parolada @', 'jdbc:oracle:thin:scott/p@ss99@//ora01:1521/svc', 'p@ss99',
    { ok: true, db_type: 'ORACLE', fields: { username: 'scott', host: 'ora01', port: 1521, database_name: 'svc' } }],
  ['ADO.NET tırnaklı parolada ;Anahtar=', 'Server=db1;User Id=sa;Password="a;Database=X";', 'a;Database=X',
    { ok: true, db_type: 'MSSQL', fields: { host: 'db1', username: 'sa' }, noFields: ['database_name'] }],
  ['JDBC MSSQL tırnaklı parola', 'jdbc:sqlserver://s:1433;user=sa;password="x;databaseName=Leak";databaseName=Real', 'x;databaseName=Leak',
    { ok: true, fields: { host: 's', port: 1433, username: 'sa', database_name: 'Real' } }],
  ['ADO.NET çift tırnaklı tırnak', "Server=db2;Database=Ops;User Id=ro;Password='it''s;Pwd=Leak9'", "it's;Pwd=Leak9",
    { ok: true, fields: { host: 'db2', database_name: 'Ops', username: 'ro' } }],
  ['kullanıcı:parola@sunucu (türsüz)', 'reader:Gizli 1@pg.local:5432/app', 'Gizli 1',
    { ok: true, typeSource: 'port', db_type: 'POSTGRESQL', fields: { username: 'reader', host: 'pg.local', port: 5432, database_name: 'app' } }],
  ['@ sonrasında sunucu yok → UNSAFE', 'postgres://u:se/cret@', 'se/cret', { ok: false, error: 'UNSAFE' }],
  ['kullanıcı bilgisi belirsiz → UNSAFE', 'scott:ti@ger/x@', 'ti@ger/x', { ok: false }],
  ['Azure: kullanıcı adı sorgu değerinde @', 'jdbc:postgresql://h:5432/db?user=admin@srv&password=p@q99', 'p@q99',
    { ok: true, fields: { host: 'h', port: 5432, username: 'admin@srv', database_name: 'db' } }],
  ['V-A: parolada virgül ek sunuculara düşmez', 'postgres://u:Gz,Leak9@h1,h2/db', 'Gz,Leak9',
    { ok: true, fields: { username: 'u', host: 'h1', extra_hosts: 'h2' } }],
  ['V-A: EZConnect Plus parola + çoklu sunucu', 'scott/Tgr,2026@o1:1521,o2:1521/SVC', 'Tgr,2026',
    { ok: true, db_type: 'ORACLE', fields: { username: 'scott', host: 'o1', database_name: 'SVC' } }],
  ['V-B: mysql:// parolada /', 'mysql://app:s3cr/et@db1:3306/x', 's3cr/et',
    { ok: true, db_type: 'MYSQL', fields: { username: 'app', host: 'db1', port: 3306, database_name: 'x' } }],
  ['V-B: mysql:// parolada @ ve /', 'mysql://app:p@ss/w0rd@db1:3306/x', 'p@ss/w0rd',
    { ok: true, db_type: 'MYSQL', fields: { username: 'app', host: 'db1', port: 3306, database_name: 'x' } }],
  ['V-B: jdbc:mariadb kullanıcı:parola@', 'jdbc:mariadb://u:pa/ss99@db1/x', 'pa/ss99',
    { ok: true, db_type: 'MYSQL', fields: { username: 'u', host: 'db1', database_name: 'x' } }],
  ['V-B: jdbc:mysql sorgu parolası', 'jdbc:mysql://db1/x?user=a&password=Secret99', 'Secret99',
    { ok: true, db_type: 'MYSQL', fields: { host: 'db1', database_name: 'x', username: 'a' } }],
]

/** Parolanın kendisi ve ≥ 4 karakterlik parçaları — hiçbir alanda / not değerinde olmamalı. */
const needles = (secret) => [secret, ...secret.split(/[@/?:;#&=%\s"']+/).filter((x) => x.length >= 4)]

describe('Y1 — parola alanlara ve notlara sızmaz', () => {
  for (const [name, input, secret, want] of SECRET_TABLE) {
    it(name, () => {
      const r = parseConnectionString(input)
      expect(r.ok, JSON.stringify(r)).toBe(want.ok)
      if ('error' in want) expect(r.error).toBe(want.error)
      if ('db_type' in want) expect(r.db_type).toBe(want.db_type)
      if ('typeSource' in want) expect(r.typeSource).toBe(want.typeSource)
      if (want.fields) expect(r.fields).toMatchObject(want.fields)
      for (const k of want.noFields || []) expect(r.fields, k).not.toHaveProperty(k)
      expect(r.hadPassword, 'parola uyarısı').toBe(true)
      const values = [...Object.values(r.fields).filter((v) => typeof v === 'string'), ...r.notes.map((n) => n.value).filter(Boolean)]
      for (const v of values) for (const nd of needles(secret)) expect(v, `"${nd}" sızdı`).not.toContain(nd)
      // parola metni sonuç nesnesinde hiçbir anahtarla taşınmaz
      expect(r).not.toHaveProperty('secrets')
      expect(JSON.stringify(r)).not.toContain(secret)
    })
  }

  it('geçersiz port notu sade belirteç değilse DEĞERSİZ (parola parçası gösterilmez)', () => {
    const r = parseConnectionString('postgres://app@db1:s3cr%t/x')
    const note = r.notes.find((n) => n.code === 'PORT_INVALID')
    expect(note).toBeTruthy()
    expect(note.value).toBeNull()
    expect(parseConnectionString('jdbc:postgresql://db:99999/x').notes.find((n) => n.code === 'PORT_INVALID').value).toBe('99999')
  })

  it('hata avı D3: not değeri YALNIZ güvenliyse gösterilir — port rakamsa, SSL kipi libpq kip adıysa; şifreleme değeri asla', () => {
    // Kimlik satırı yanlışlıkla yapıştırıldı (`@` yok — parola uyarısı da tetiklenmez): "port" parolanın kendisi
    const cred = parseConnectionString('app_user:S3cretPass')
    const portNote = cred.notes.find((n) => n.code === 'PORT_INVALID')
    expect(portNote).toBeTruthy()
    expect(portNote.value).toBeNull()
    expect(JSON.stringify(cred)).not.toContain('S3cretPass')
    // Parolada `?` + sorguda `@`: yetki bölümü parolanın `?`'inden kesilir, "port" parolanın başı olur
    const cut = parseConnectionString('postgresql://u:Pa?ss@h/db?user=a@b')
    for (const n of cut.notes) expect(n.value ?? null, n.code).toBeNull()
    expect(JSON.stringify(cut.notes)).not.toMatch(/Pa/)
    // Rakam port değeri gösterilir; libpq SSL kipi adıyla; tanınmayan SSL / şifreleme değeri gösterilmez
    expect(parseConnectionString('jdbc:postgresql://db:99999/x').notes.find((n) => n.code === 'PORT_INVALID').value).toBe('99999')
    expect(parseConnectionString('jdbc:postgresql://db/x?sslmode=verify-ca').notes.find((n) => n.code === 'SSL_MODE_IGNORED').value).toBe('verify-ca')
    expect(parseConnectionString('jdbc:postgresql://db/x?sslmode=Gizli99').notes.find((n) => n.code === 'SSL_MODE_IGNORED').value).toBeNull()
    expect(parseConnectionString('jdbc:sqlserver://s;encrypt=maybe').notes.find((n) => n.code === 'ENCRYPT_IGNORED').value).toBeNull()
    // Ayraçsız `;` içeren parolanın parçası şifreleme değeri gibi okunsa da gösterilmez
    const semi = parseConnectionString('Server=db1;User Id=sa;Password=ab;encrypt=Kuzu2026;Database=Ops')
    expect(semi.notes.find((n) => n.code === 'ENCRYPT_IGNORED').value).toBeNull()
  })

  it('başarılı ayrıştırmada da parola izi uyarılır (containsPassword her yolda)', () => {
    expect(parseConnectionString('scott/tiger@db1:1521/ORCL').hadPassword).toBe(true)
    expect(parseConnectionString('user@db.example.com:5432/orders')).toMatchObject({ ok: true, hadPassword: false, fields: { username: 'user' } })
    expect(containsPassword('scott/tiger@db1')).toBe(true)
    expect(containsPassword('reader:x@h')).toBe(true)
    expect(containsPassword('db.example.com:5432/orders')).toBe(false)
    // parolasız şemalı dizeler parola sayılmaz
    expect(parseConnectionString('jdbc:oracle:thin:@//ora01:1521/svc').hadPassword).toBe(false)
    expect(parseConnectionString('postgres://reader@pg.local/app').hadPassword).toBe(false)
  })
})

describe('applyConnectionString — forma uygulama', () => {
  const base = { ...emptyForm(3), password: 'yazilan', password_set: true, password_clear: false }

  it('açık türlü dize türü değiştirir, türe ait olmayan alan uygulanmaz, parola alanlarına dokunulmaz', () => {
    const p = parseConnectionString('jdbc:sqlserver://sql01:1433;databaseName=Sales;encrypt=false;user=ro;password=gizli')
    const out = applyConnectionString(base, p)
    expect(out.typeChanged).toBe(true)
    expect(out.form).toMatchObject({ db_type: 'MSSQL', host: 'sql01', port: '1433', database_name: 'Sales', mssql_encrypt: false, username: 'ro' })
    expect(out.form.password).toBe('yazilan')
    expect(out.form.password_set).toBe(true)
    expect(out.form.password_clear).toBe(false)
    expect(out.filled).toEqual(['db_type', 'host', 'port', 'database_name', 'username', 'mssql_encrypt'])
  })

  it('portsuz açık tür: varsayılan port yeni türün varsayılanına geçer', () => {
    const out = applyConnectionString(base, parseConnectionString('jdbc:oracle:thin:@//ora01/svc'))
    expect(out.form).toMatchObject({ db_type: 'ORACLE', port: '1521', database_name: 'svc', oracle_mode: 'SERVICE' })
    expect(out.filled).not.toContain('port')
  })

  it('PG formunda ssl_mode uygulanır; MSSQL formunda uygulanmaz', () => {
    const pg = applyConnectionString(base, parseConnectionString('jdbc:postgresql://db/x?sslmode=disable'))
    expect(pg.form.ssl_mode).toBe('disable')
    expect(pg.filled).toContain('ssl_mode')
  })

  it('Oracle TCPS: varsayılan port 2484 olur; elle yazılan port korunur', () => {
    const ora = { ...emptyForm(3, 'ORACLE') }
    const out = applyConnectionString(ora, parseConnectionString('jdbc:oracle:thin:@tcps://ora01/svc'))
    expect(out.form).toMatchObject({ oracle_tcps: true, port: '2484' })
    expect(out.filled).toContain('oracle_tcps')
    const custom = applyConnectionString({ ...ora, port: '1600' }, parseConnectionString('jdbc:oracle:thin:@tcps://ora01/svc'))
    expect(custom.form.port).toBe('1600')
  })

  it('türsüz dizede tür yalnız önerilir; öneri uygulanınca port korunur', () => {
    const out = applyConnectionString(base, parseConnectionString('db.example.com:1433/Sales'))
    expect(out.typeChanged).toBe(false)
    expect(out.suggestType).toBe('MSSQL')
    expect(out.form).toMatchObject({ db_type: 'POSTGRESQL', port: '1433', host: 'db.example.com' })
    expect(applySuggestedType(out.form, 'MSSQL')).toMatchObject({ db_type: 'MSSQL', port: '1433' })
  })

  it('hata avı O2: portsuz adlandırılmış örnek — varsayılan port BOŞALTILIR (kayıt alan hatasıyla durur), elle yazılan port korunur', () => {
    for (const conn of ['jdbc:sqlserver://db1\\INST2;databaseName=X', 'Server=db1\\INST2;Database=X', 'jdbc:jtds:sqlserver://db1:1433/X;instance=INST2']) {
      const p = parseConnectionString(conn)
      expect(p.notes.map((n) => n.code), conn).toContain('INSTANCE_NEEDS_PORT')
      // PostgreSQL formundan (tür değişir → 1433) ve SQL Server formundan (1433)
      for (const start of [base, { ...emptyForm(3, 'MSSQL') }]) {
        const out = applyConnectionString(start, p)
        expect(out.form.db_type).toBe('MSSQL')
        expect(out.form.mssql_instance, conn).toBe('INST2')
        expect(out.form.port, `${conn}: port 1433 sessizce kalmamalı`).toBe('')
        expect(out.filled).not.toContain('port')
      }
      const custom = applyConnectionString({ ...emptyForm(3, 'MSSQL'), port: '14331' }, p)
      expect(custom.form.port, 'elle yazılan port korunur').toBe('14331')
    }
    // Örneğin kendi portu dizede → port yazılır, not yok
    const withPort = applyConnectionString(base, parseConnectionString('Server=db1\\INST2,14331;Database=X'))
    expect(withPort.form.port).toBe('14331')
    // Örneksiz portsuz dize: varsayılan port olduğu gibi (değişmeyen davranış)
    const plain = applyConnectionString({ ...emptyForm(3, 'MSSQL') }, parseConnectionString('Server=db1;Database=X'))
    expect(plain.form.port).toBe('1433')
  })

  it('V-A: ek sunucular ve hedef türü PG formuna uygulanır; tek sunuculu dize eski ek sunucuları temizler', () => {
    const pg = applyConnectionString(base, parseConnectionString('jdbc:postgresql://h1:5432,h2:5433/db?targetServerType=secondary'))
    expect(pg.form).toMatchObject({ host: 'h1', extra_hosts: 'h2:5433', pg_target_server_type: 'secondary' })
    expect(pg.filled).toEqual(expect.arrayContaining(['extra_hosts', 'pg_target_server_type']))
    const single = applyConnectionString(pg.form, parseConnectionString('jdbc:postgresql://h9/db'))
    expect(single.form.extra_hosts).toBe('')
    expect(single.form.host).toBe('h9')
  })

  it('V-A: MSSQL anahtarları yalnız MSSQL formunda; ek sunucular MSSQL formuna uygulanmaz', () => {
    const ms = applyConnectionString({ ...emptyForm(3, 'MSSQL') },
      parseConnectionString('jdbc:sqlserver://ag:1433;databaseName=X;applicationIntent=ReadOnly;multiSubnetFailover=true'))
    expect(ms.form).toMatchObject({ mssql_read_only_intent: true, mssql_multi_subnet_failover: true })
    const ora = applyConnectionString({ ...emptyForm(3, 'ORACLE') }, parseConnectionString('jdbc:oracle:thin:@//o1:1521,o2:1521/svc'))
    expect(ora.form.extra_hosts).toBe('o2:1521')
  })

  it('V-B: MySQL — tür değişir, varsayılan port 3306, TLS kipi yalnız MySQL kip listesindeyse uygulanır, ek sunucu yazılmaz', () => {
    const my = applyConnectionString(base, parseConnectionString('jdbc:mysql://db1/odeme?sslMode=VERIFY_CA'))
    expect(my.typeChanged).toBe(true)
    expect(my.form).toMatchObject({ db_type: 'MYSQL', port: '3306', host: 'db1', database_name: 'odeme', ssl_mode: 'verify-ca' })
    expect(my.form.password).toBe('yazilan')
    // PostgreSQL kipi (require) MySQL formuna, MySQL kipi (trust) PostgreSQL formuna yazılmaz
    const pgOnMy = applyConnectionString(my.form, { ...parseConnectionString('jdbc:postgresql://db2/x?sslmode=require'), db_type: 'MYSQL' })
    expect(pgOnMy.form.ssl_mode).toBe('verify-ca')
    const multi = applyConnectionString(my.form, parseConnectionString('jdbc:mysql://db7:3306,db8:3306/x'))
    expect(multi.form.extra_hosts ?? '').toBe('')
    expect(multi.form.host).toBe('db7')
  })

  it('başarısız ayrıştırma formu değiştirmez', () => {
    const out = applyConnectionString(base, parseConnectionString('x y z'))
    expect(out.form).toBe(base)
    expect(out.filled).toEqual([])
  })
})
