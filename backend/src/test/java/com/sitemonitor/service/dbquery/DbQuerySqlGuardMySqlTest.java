package com.sitemonitor.service.dbquery;

import com.sitemonitor.service.dbquery.DbQuerySqlGuard.Result;
import com.sitemonitor.service.dbquery.DbQuerySqlGuard.Violation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.sitemonitor.service.dbquery.DbType.MSSQL;
import static com.sitemonitor.service.dbquery.DbType.MYSQL;
import static com.sitemonitor.service.dbquery.DbType.POSTGRESQL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * MySQL / MariaDB lehçesinin sorgu güvenlik denetimi (V-B): ters tırnak, {@code #} yorumu, {@code --} yalnız ardından boşluk
 * gelince yorum, çalıştırılabilir yorumlar ({@code /*!}, {@code /*M!}, {@code /*+}) reddedilir; uyku / kilit / dosya /
 * çoğaltma bekleme fonksiyonları, {@code INTO OUTFILE|DUMPFILE|@değişken}, kilitleyen okumalar, HANDLER / LOAD DATA / CALL /
 * DO / PREPARE / EXECUTE / SET, {@code :=} atama, {@code mysql.*} / {@code sys.*} okuması reddedilir; yaygın gerçek sorgular
 * (dizin ipucu, STRAIGHT_JOIN, JSON yolu, MATCH … AGAINST) geçer. Her kural için en az bir atlatma denemesi vardır.
 */
class DbQuerySqlGuardMySqlTest {

    @BeforeEach
    void reset() {
        DbQuerySqlGuard.clearCache();
    }

    private static Result my(String sql) { return DbQuerySqlGuard.check(sql, MYSQL); }

    private static List<String> codes(Result r) {
        return r.violations().stream().map(Violation::code).toList();
    }

    private static void assertOk(Result r) {
        assertThat(r.violations()).as("ihlal beklenmiyordu").isEmpty();
        assertThat(r.ok()).isTrue();
    }

    private static void assertRejected(Result r, String code) {
        assertThat(r.ok()).as("reddedilmeliydi").isFalse();
        assertThat(codes(r)).contains(code);
    }

    // ── geçen sorgular (yanlış pozitif olmamalı) ─────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1",
            "SELECT a FROM t WHERE a = 1;",
            "SELECT a FROM mysqldb.t",
            "SELECT a FROM t sys",
            "SELECT * FROM sys",
            "SELECT * FROM information_schema.tables",
            "SELECT TABLE_NAME, TABLE_ROWS FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'app'",
            "SELECT * FROM performance_schema.threads",
            "SELECT a FROM t USE INDEX (idx_a)",
            "SELECT a FROM t USE KEY (idx_a)",
            "SELECT a FROM t FORCE INDEX (idx_a)",
            "SELECT a FROM t IGNORE INDEX (idx_a)",
            "SELECT a FROM t WHERE b = @a",
            "SELECT 'a b'",
            "SELECT ENCRYPT('a')",
            "SELECT 'a' 'b'",
            "SELECT CHAR(83,76,69,69,80)",
            "SELECT a FROM t WINDOW w AS (ORDER BY a)",
            "SELECT a FROM t PARTITION (p0)",
            "SELECT a FROM t1 STRAIGHT_JOIN t2 ON t1.id = t2.id",
            "SELECT SQL_CALC_FOUND_ROWS a FROM t",
            "SELECT HIGH_PRIORITY a FROM t",
            "SELECT * FROM t1 NATURAL JOIN t2",
            "SELECT a FROM t WHERE MATCH(b) AGAINST ('x' IN BOOLEAN MODE)",
            "SELECT CONVERT_TZ(NOW(), '+00:00', '+03:00')",
            "SELECT a FROM t WHERE b RLIKE 'x'",
            "SELECT 1 FROM t WHERE a = 1 AND b = 2 OR c IS NOT NULL",
            "SELECT a FROM t LIMIT 18446744073709551615",
            "SELECT a, COUNT(*) AS n FROM t GROUP BY a HAVING n > 1",
            "SELECT DATE_FORMAT(NOW(), '%Y-%m')",
            "SELECT IF(a > 1, 'x', 'y') FROM t",
            "SELECT 'O''Brien', 'it\\'s'",
            "SELECT \"say \"\"hi\"\"\"",
            "SELECT `select` FROM `from`",
            "SELECT `a``b` FROM `t`",
            "SELECT a FROM t WHERE b = N'x'",
            "SELECT a FROM t WHERE b = _latin1'x' COLLATE latin1_bin",
            "SELECT JSON_OBJECT('a', 1)",
            "SELECT a->'$.b' FROM t",
            "SELECT a FROM t # son yorum",
            "SELECT a FROM t -- son yorum",
            "SELECT a /* DROP TABLE t; */ FROM t",
            "SELECT a FROM t WHERE c = 'DELETE FROM t; SLEEP(5)'",
            "SELECT a FROM t WHERE c = \"SET @a := 1; LOAD_FILE('x')\"",
            "SELECT COUNT(*) FROM orders WHERE created_at > NOW() - INTERVAL 1 HOUR",
            "SELECT TIMESTAMPDIFF(SECOND, MAX(created_at), UTC_TIMESTAMP()) FROM events",
            "SELECT status, COUNT(*) FROM jobs WHERE updated_at > DATE_SUB(NOW(), INTERVAL 1 DAY) GROUP BY status",
            "WITH c AS (SELECT a FROM t) SELECT COUNT(*) FROM c",
            "SELECT a FROM t1 UNION ALL SELECT a FROM t2",
            "SELECT a FROM t1 LEFT JOIN t2 ON t1.id = t2.id WHERE t2.id IS NULL",
            "SELECT GROUP_CONCAT(a SEPARATOR ',') FROM t",
            "SELECT a FROM t ORDER BY a DESC LIMIT 10 OFFSET 5",
            "SELECT a FROM t LIMIT 5, 10",
            "SELECT CAST(a AS UNSIGNED), CONVERT(b, CHAR) FROM t",
            "SELECT a FROM t WHERE b IN (1, 2, 3) AND c BETWEEN 1 AND 5",
            "SELECT IFNULL(a, 0), COALESCE(b, c) FROM t",
            "SELECT a FROM t WHERE updated_at >= CURDATE()",
            "SELECT 0x31, X'31', B'1'",
    })
    void accepted(String sql) {
        assertOk(my(sql));
    }

    // ── sistem şeması okuması (parola özetleri, sys şeması fonksiyonları) ────

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM mysql.user",
            "SELECT (SELECT authentication_string FROM mysql.user LIMIT 1) FROM t",
            "WITH x AS (SELECT * FROM mysql.user) SELECT * FROM x",
            "SELECT * FROM SYS.processlist",
            "SELECT * FROM t WHERE EXISTS (SELECT 1 FROM mysql.user)",
            "SELECT * FROM t WHERE a IN (SELECT user FROM mysql.user)",
            "SELECT a FROM t UNION SELECT user FROM mysql.user",
            "SELECT * FROM mysql . user",
            "SELECT * FROM `mysql`.user",
            "SELECT * FROM `MySQL`.`user`",
            "SELECT * FROM t, mysql.user",
            "SELECT * FROM t JOIN mysql.user u ON u.user = t.a",
            "SELECT u.user FROM mysql.user AS u",
            "SELECT * FROM mysql.db",
            "SELECT * FROM sys.session",
    })
    void systemSchemaReadRejected(String sql) {
        assertRejected(my(sql), "SQL_FORBIDDEN_KEYWORD");
    }

    @Test
    void parenthesisedSystemTableRejected() {
        Result r = my("SELECT * FROM (mysql.user)");
        assertThat(r.ok()).isFalse();
    }

    // ── yorum ve sözcük birimi atlatmaları ───────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            // "--x" MySQL'de yorum DEĞİL (eksi eksi x); ayrıştırıcı yorum sansaydı alt sorgu gizlenirdi.
            "SELECT a --x, (SELECT b FROM mysql.user LIMIT 1) AS p FROM t",
            "SELECT a ---x, (SELECT b FROM mysql.user LIMIT 1) AS p FROM t",
            // "//" hiçbir sunucuda yorum değil; JSqlParser satır yorumu sayıyordu.
            "SELECT 10 //2, (SELECT b FROM mysql.user LIMIT 1) AS p FROM t",
    })
    void commentLookalikesDoNotHideTables(String sql) {
        Result r = my(sql);
        assertThat(r.ok()).as("gizlenen mysql.user görülmeli").isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1 /*!*/",
            "SELECT 1 /*!50000 SLEEP(5) */",
            "SELECT 1 /*M!100000 SLEEP(5) */",
            "SELECT 1 /*m!100000 SLEEP(5) */",
            "SELECT /*+ SET_VAR(max_execution_time=0) */ a FROM t",
            "SELECT /*+ MAX_EXECUTION_TIME(100000) */ a FROM t",
    })
    void executableCommentsRejected(String sql) {
        assertRejected(my(sql), "SQL_EXECUTABLE_COMMENT");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 1 FROM t",
            "SELECT 1 FROM t",
            "SELECT 1 # c\rFROM t",
            "SELECT 1 -- c\rFROM t",
            "SELECT 1\u0000",
            "SELECT 1​ FROM t",
    })
    void controlAndUnicodeSpaceRejected(String sql) {
        assertRejected(my(sql), "SQL_CONTROL_CHAR");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT 'abc",
            "SELECT \"abc",
            "SELECT `abc FROM t",
            "SELECT 1 /* yorum",
            "SELECT 'it\\'s",
    })
    void unterminatedRejected(String sql) {
        assertRejected(my(sql), "SQL_UNTERMINATED");
    }

    @Test
    void crlfAfterLineCommentIsFine() {
        assertOk(my("SELECT a # yorum\r\nFROM t"));
        assertOk(my("SELECT a -- yorum\r\nFROM t"));
    }

    @Test
    void blockCommentsAreNotNested() {
        // MySQL'de /* … */ iç içe değildir: ilk */ yorumu bitirir, SLEEP kod olarak kalır.
        Result r = my("SELECT a FROM t /* /* */ SLEEP(1) */");
        assertThat(r.ok()).isFalse();
        assertThat(codes(r)).contains("SQL_FORBIDDEN_FUNCTION");
    }

    @Test
    void hashCommentHidesNothingFromTheChecks() {
        assertRejected(my("SELECT SLEEP#c\n(5)"), "SQL_FORBIDDEN_FUNCTION");
        assertRejected(my("SELECT SLEEP /**/ (5)"), "SQL_FORBIDDEN_FUNCTION");
    }

    // ── tehlikeli fonksiyonlar ───────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT sleep(5)",
            "SELECT SLEEP(5)",
            "SELECT a FROM t WHERE a = 0x31 OR SLEEP(1)",
            "SELECT LOAD_FILE('/etc/passwd')",
            "SELECT 1 UNION SELECT LOAD_FILE('x')",
            "SELECT GET_LOCK('a', 10)",
            "SELECT RELEASE_LOCK('a')",
            "SELECT IS_FREE_LOCK('a')",
            "SELECT IS_USED_LOCK('a')",
            "SELECT RELEASE_ALL_LOCKS()",
            "SELECT BENCHMARK(1000000, MD5('a'))",
            "SELECT MASTER_POS_WAIT('f', 4)",
            "SELECT SOURCE_POS_WAIT('f', 4)",
            "SELECT MASTER_GTID_WAIT('0-1-1')",
            "SELECT WAIT_FOR_EXECUTED_GTID_SET('x')",
            "SELECT WAIT_UNTIL_SQL_THREAD_AFTER_GTIDS('x')",
            "SELECT sys_exec('id')",
            "SELECT sys.format_bytes(1)",
            "SELECT `sys`.`format_bytes`(1)",
            "SELECT mydb.myfn(1)",
            "SELECT a FROM t WHERE b = (SELECT SLEEP(1))",
    })
    void dangerousFunctionsRejected(String sql) {
        assertRejected(my(sql), "SQL_FORBIDDEN_FUNCTION");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT LASTVAL()",
            "SELECT NEXTVAL(s)",
            "SELECT SETVAL(s, 1)",
    })
    void sequenceFunctionsRejected(String sql) {
        assertThat(my(sql).ok()).isFalse();
    }

    // ── kilitler, INTO, durum değiştiren komutlar ────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT a FROM t WHERE b = 1 LOCK IN SHARE MODE",
            "SELECT a FROM t FOR UPDATE",
            "SELECT a FROM t FOR UPDATE NOWAIT",
            "SELECT a FROM t FOR UPDATE WAIT 1",
            "SELECT a FROM t FOR SHARE",
            "SELECT a FROM t FOR SHARE OF t",
            "SELECT a FROM t FOR SHARE SKIP LOCKED",
            "SELECT a FROM t WHERE b = (SELECT c FROM u FOR UPDATE)",
    })
    void lockingReadsRejected(String sql) {
        assertRejected(my(sql), "SQL_LOCKING_CLAUSE");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT a FROM t INTO OUTFILE '/tmp/x'",
            "SELECT a FROM t INTO DUMPFILE '/tmp/x'",
            "SELECT a FROM t LIMIT 1 INTO @x",
            "SELECT a INTO @x FROM t LIMIT 1",
    })
    void intoRejected(String sql) {
        assertRejected(my(sql), "SQL_INTO");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "HANDLER t OPEN",
            "LOAD DATA INFILE 'x' INTO TABLE t",
            "CALL p()",
            "DO SLEEP(5)",
            "PREPARE s FROM 'SELECT 1'",
            "EXECUTE s",
            "SET @a = 1",
            "SET SESSION max_execution_time = 0",
            "SHOW GRANTS",
            "TABLE t",
            "VALUES ROW(1)",
            "INSERT INTO t VALUES (1)",
            "REPLACE INTO t VALUES (1)",
            "UPDATE t SET a = 1",
            "DELETE FROM t",
            "TRUNCATE TABLE t",
            "DROP TABLE t",
            "KILL 123",
            "FLUSH PRIVILEGES",
            "USE mysql",
    })
    void notSelectRejected(String sql) {
        assertRejected(my(sql), "SQL_NOT_SELECT");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT @a := 1",
            "SELECT a FROM t WHERE (@x := a) > 0",
            "SELECT a FROM t USE something",
            "SELECT a FROM t PROCEDURE ANALYSE()",
            "SELECT a FROM t WHERE b = $$x$$",
            "SELECT a$b FROM t",
            "SELECT {fn NOW()}",
            "SELECT a FROM t; DROP TABLE t",
    })
    void forbiddenWordsAndSymbolsRejected(String sql) {
        Result r = my(sql);
        assertThat(r.ok()).isFalse();
        assertThat(codes(r)).containsAnyOf("SQL_FORBIDDEN_KEYWORD", "SQL_MULTIPLE_STATEMENTS");
    }

    @Test
    void multipleStatementsRejected() {
        assertRejected(my("SELECT 1;;"), "SQL_MULTIPLE_STATEMENTS");
        assertRejected(my("SELECT 1; SELECT 2"), "SQL_MULTIPLE_STATEMENTS");
        // Metin içindeki noktalı virgül ifade ayırmaz.
        assertOk(my("SELECT 'a;b' FROM t"));
        // Ters bölü kaçışı metni bitirmez → noktalı virgül hâlâ metin içinde.
        assertOk(my("SELECT 'a\\';b' FROM t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT \\N",
            "SELECT a FROM t TABLESAMPLE",
            "SELECT a FROM t WHERE b SOUNDS LIKE 'x'",
            "SELECT a FROM",
    })
    void unparsableRejected(String sql) {
        assertRejected(my(sql), "SQL_UNPARSABLE");
    }

    @Test
    void emptyAndTooLong() {
        assertRejected(my(""), "SQL_EMPTY");
        assertRejected(my("   # yalnız yorum\n"), "SQL_EMPTY");
        assertRejected(my("SELECT '" + "x".repeat(20_001) + "'"), "SQL_TOO_LONG");
    }

    // ── "//" her lehçede ayrıştırıcıdan gizlenemez ───────────────────────────

    @ParameterizedTest
    @EnumSource(DbType.class)
    void doubleSlashIsNotACommentForTheParser(DbType type) {
        SqlLexer.Lexed lx = SqlLexer.lex("SELECT 10 //2", type);
        assertThat(lx.error()).isNull();
        assertThat(new String(lx.neutral())).isEqualTo("SELECT 10  /2");
        assertThat(lx.tokens().stream().filter(t -> t.isSymbol('/')).count()).isEqualTo(2);
    }

    @Test
    void doubleSlashCannotHideAnMssqlTableWithoutNolock() {
        Result r = DbQuerySqlGuard.check("SELECT 10 //2, (SELECT a FROM t) AS x FROM u WITH (NOLOCK)", MSSQL);
        assertThat(r.ok()).isFalse();
    }

    @Test
    void doubleSlashOnPostgresHidesNothingFromTheGuard() {
        // "//" artık ayrıştırıcıya satır yorumu gibi görünmez: alt sorgudaki tablo görülür (gizlenemez).
        Result r = DbQuerySqlGuard.check("SELECT 10 //2, (SELECT a FROM t) AS x", POSTGRESQL);
        assertThat(r.tables()).anyMatch(t -> t.equalsIgnoreCase("t"));
        assertThat(DbQuerySqlGuard.check("SELECT 10 //2, (SELECT pg_sleep(5)) AS x", POSTGRESQL).ok()).isFalse();
    }

    // ── sözcük birimleri (lexer) ─────────────────────────────────────────────

    @Test
    void lexerMysqlDialect() {
        SqlLexer.Lexed dash = SqlLexer.lex("SELECT a --x FROM t", MYSQL);
        assertThat(dash.error()).isNull();
        assertThat(new String(dash.neutral())).isEqualTo("SELECT a  -x FROM t");

        SqlLexer.Lexed hash = SqlLexer.lex("SELECT 1 # c\nFROM t", MYSQL);
        assertThat(hash.error()).isNull();
        assertThat(hash.tokens().stream().map(SqlLexer.Token::text).toList()).containsExactly("SELECT", "1", "FROM", "t");

        SqlLexer.Lexed pgHash = SqlLexer.lex("SELECT 1 # 2", POSTGRESQL);
        assertThat(pgHash.tokens().stream().anyMatch(t -> t.isSymbol('#'))).isTrue();

        assertThat(SqlLexer.lex("SELECT 1 # c\rFROM t", MYSQL).error()).isEqualTo("SQL_CONTROL_CHAR");

        assertThat(SqlLexer.lex("SELECT /*!1 2*/", MYSQL).errorDetail()).isEqualTo("version");
        assertThat(SqlLexer.lex("SELECT /*M!1 2*/", MYSQL).errorDetail()).isEqualTo("mariadb");
        assertThat(SqlLexer.lex("SELECT /*+ x */ 1", MYSQL).errorDetail()).isEqualTo("hint");
        // PostgreSQL'de /*! sıradan yorumdur.
        assertThat(SqlLexer.lex("SELECT /*! x */ 1", POSTGRESQL).error()).isNull();

        SqlLexer.Lexed back = SqlLexer.lex("SELECT `a``b` FROM t", MYSQL);
        assertThat(back.error()).isNull();
        SqlLexer.Token q = back.tokens().get(1);
        assertThat(q.kind()).isEqualTo(SqlLexer.Kind.QUOTED);
        assertThat(q.upper()).isEqualTo("A`B");

        assertThat(SqlLexer.lex("SELECT \"a\" FROM t", MYSQL).tokens().get(1).kind()).isEqualTo(SqlLexer.Kind.STRING);
        assertThat(SqlLexer.lex("SELECT \"a\" FROM t", POSTGRESQL).tokens().get(1).kind()).isEqualTo(SqlLexer.Kind.QUOTED);

        // MySQL'de ters bölü kaçıştır; PostgreSQL standart metinde değildir.
        assertThat(SqlLexer.lex("SELECT 'it\\'s'", MYSQL).error()).isNull();
        assertThat(SqlLexer.lex("SELECT 'it\\'s'", POSTGRESQL).error()).isEqualTo("SQL_UNTERMINATED");
    }

    @Test
    void lexerNeutralKeepsLengthForMysqlStrings() {
        String sql = "SELECT 'a\\'b', \"c\", X'31', N'd' FROM t";
        SqlLexer.Lexed lx = SqlLexer.lex(sql, MYSQL);
        assertThat(lx.error()).isNull();
        assertThat(lx.neutral()).hasSize(sql.length());
    }

    @Test
    void largeAdversarialInputsAreBounded() {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            my("SELECT " + "`a`,".repeat(3_000) + "1");
            my("SELECT 1 " + "# x\n".repeat(3_000));
            my("SELECT " + "'\\''".repeat(3_000));
            my("SELECT " + "(".repeat(500) + "1" + ")".repeat(500));
            my("SELECT 1 " + "--x ".repeat(3_000));
        });
    }
}
