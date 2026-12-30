package com.awesomedesk.j_planner.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 앱 DB 계정 권한 파일 db/grants (#499, 07 11-6)이 마이그레이션·소스와 맞는지. 파일만 읽는다 — DB에 적용하지 않는다 */
class GrantFilesTest {

    private static final Path GRANTS = Path.of("db/grants");
    private static final Pattern GRANT = Pattern.compile("GRANT ([A-Z, ]+) ON jp\\.(\\S+)\\s+TO '(\\w+)'@'%'");
    private static final Set<String> READ_WRITE = Set.of("SELECT", "INSERT", "UPDATE", "DELETE");

    @Test
    @DisplayName("앱 계정은 audit_logs를 읽고 더하기만 할 수 있다 — 고치기·지우기 권한이 없다")
    void auditLogsAppendOnly() throws IOException {
        assertThat(appGrants().get("audit_logs")).isEqualTo(Set.of("SELECT", "INSERT"));
    }

    @Test
    @DisplayName("앱 계정은 마이그레이션이 만든 나머지 테이블을 모두 읽고 쓰고 지울 수 있다 — 휴면·탈퇴·정리 작업이 막히지 않게. 새 테이블을 빠뜨리면 실패")
    void everyOtherTable() throws IOException {
        Map<String, Set<String>> grants = appGrants();
        Set<String> tables = migrationTables();
        assertThat(tables).contains("users", "dormant_profiles", "audit_logs").hasSizeGreaterThan(10);
        assertThat(grants.keySet()).isEqualTo(tables); // 뷰·flyway_schema_history·스키마 전체(*)는 없다
        grants.forEach((table, privileges) -> {
            if (!table.equals("audit_logs")) {
                assertThat(privileges).as(table).isEqualTo(READ_WRITE);
            }
        });
    }

    @Test
    @DisplayName("소스 코드가 audit_logs에 하는 일은 INSERT·SELECT뿐이다 (지울 테이블 목록에도 없다)")
    void sourceOnlyAppends() throws IOException {
        Pattern allowed = Pattern.compile("(INSERT INTO|(?<!DELETE )FROM) audit_logs\\b|Tags\\.of\\(\"table\", \"audit_logs\"\\)"); // 지표 이름표는 SQL이 아니다
        int found = 0;
        for (Path file : files(Path.of("src/main/java"), ".java")) {
            String code = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
            Matcher any = Pattern.compile("\\baudit_logs\\b").matcher(code);
            int count = 0;
            while (any.find()) {
                count++;
            }
            assertThat((int) allowed.matcher(code).results().count()).as(file.toString()).isEqualTo(count);
            found += count;
        }
        assertThat(found).isPositive();
    }

    @Test
    @DisplayName("1년 정리 프로시저: 받는 값이 없고, 시각은 접속한 쪽이 바꿀 수 없는 SYSDATE()를 한국 시간으로 고정해서만 쓴다 (D-144, #508)")
    void purgeProcedure() throws IOException {
        String sql = sql(GRANTS.resolve("40-audit-purge.sql"));
        assertThat(sql).contains("CREATE DEFINER = 'jp_audit_purger'@'localhost' PROCEDURE jp.purge_old_audit_logs()", "SQL SECURITY DEFINER",
            "SET SESSION time_zone = '+09:00'", "SYSDATE()", "INTERVAL 1 YEAR", "DELETE FROM jp.audit_logs WHERE created_at < v_cutoff", "LIMIT 1000");
        // SET timestamp로 속일 수 있는 함수는 쓰지 않는다
        assertThat(sql).doesNotContainPattern("(?i)\\b(NOW|CURDATE|CURTIME|CURRENT_TIMESTAMP|CURRENT_DATE|LOCALTIME|LOCALTIMESTAMP|UTC_TIMESTAMP|UTC_DATE|UNIX_TIMESTAMP)\\b");
        assertThat(sql.split("DELETE FROM", -1)).as("지우는 문장은 하나").hasSize(2);
    }

    @Test
    @DisplayName("프로시저 주인은 잠긴 계정이고 audit_logs만 만진다. 앱 계정은 그 프로시저의 실행 권한 하나만 더 가진다")
    void purgeAccounts() throws IOException {
        String all = "";
        for (Path file : files(GRANTS, ".sql")) {
            all += sql(file);
        }
        assertThat(all).containsPattern("CREATE USER IF NOT EXISTS 'jp_audit_purger'@'localhost' IDENTIFIED BY RANDOM PASSWORD ACCOUNT LOCK;");
        assertThat(grantsTo(all, "jp_audit_purger")).containsExactlyInAnyOrder(
            "SELECT, DELETE ON jp.audit_logs", "EXECUTE ON PROCEDURE jp.purge_old_audit_logs");
        assertThat(grantsTo(all, "jp_app").stream().filter(g -> !g.matches("[A-Z, ]+ ON jp\\.[a-z_]+")))
            .containsExactly("EXECUTE ON PROCEDURE jp.purge_old_audit_logs");
    }

    private static List<String> grantsTo(String sql, String account) {
        return Pattern.compile("GRANT ([^;]+?)\\s+TO '" + account + "'@").matcher(sql).results().map(m -> m.group(1)).toList();
    }

    @Test
    @DisplayName("권한 파일에 진짜 비밀번호가 없고, 앱 계정에 권한을 넘기는 권한(GRANT OPTION)·전체 권한이 없다")
    void noSecrets() throws IOException {
        for (Path file : files(GRANTS, ".sql")) {
            String sql = sql(file);
            assertThat(sql).doesNotContain("GRANT OPTION", "ALL PRIVILEGES", "*.*");
            Matcher password = Pattern.compile("IDENTIFIED BY '([^']*)'").matcher(sql);
            while (password.find()) {
                assertThat(password.group(1)).matches("\\$\\{JP_[A-Z_]+}");
            }
        }
    }

    private static Map<String, Set<String>> appGrants() throws IOException {
        Map<String, Set<String>> grants = new TreeMap<>();
        for (Path file : files(GRANTS, ".sql")) {
            Matcher m = GRANT.matcher(sql(file));
            while (m.find()) {
                if (m.group(3).equals("jp_app")) {
                    grants.computeIfAbsent(m.group(2), t -> new TreeSet<>()).addAll(Stream.of(m.group(1).split(",")).map(String::strip).toList());
                }
            }
        }
        return grants;
    }

    private static Set<String> migrationTables() throws IOException {
        Set<String> tables = new TreeSet<>();
        for (Path file : files(Path.of("src/main/resources/db/migration"), ".sql")) {
            Matcher m = Pattern.compile("(?i)CREATE TABLE (?:IF NOT EXISTS )?`?(\\w+)`?").matcher(sql(file));
            while (m.find()) {
                tables.add(m.group(1));
            }
        }
        return tables;
    }

    private static String sql(Path file) throws IOException {
        return Files.readString(file).replaceAll("(?m)--.*$", "");
    }

    private static List<Path> files(Path root, String suffix) throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }
        try (Stream<Path> found = Files.walk(root)) {
            return found.filter(p -> p.toString().endsWith(suffix)).sorted().collect(Collectors.toList());
        }
    }
}
