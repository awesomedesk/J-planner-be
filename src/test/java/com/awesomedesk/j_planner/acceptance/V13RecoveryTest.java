package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awesomedesk.j_planner.support.IntegrationTest;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * #333: V13(휴면 회원의 구글 이메일 분리)이 중간에 끊겨도 값이 사라지지 않고 다시 돌릴 수 있는지, 되돌리기 SQL이 빠짐없이 돌려놓는지.
 * 따로 쓰는 {@code jp_test_migration} DB에서 V12까지 만든 뒤 확인한다 (US32UserDataAcceptanceTest AC3과 같은 DB).
 *
 * 실행 단위 (MySQL 8.4, Flyway 12.4): 칸 더하기(DDL)는 그 자리에서 커밋되고, 값 옮기기 두 문장과 Flyway 이력 행은 한 트랜잭션이다.
 */
class V13RecoveryTest extends IntegrationTest {

    private static final String BEFORE_V13 = "101:-/a@gmail.test 102:-/none 103:-/active@gmail.test 104:-/-";
    private static final String SEPARATED = "101:a@gmail.test/- 102:-/none 103:-/active@gmail.test 104:-/-";

    private DriverManagerDataSource dataSource;
    private JdbcTemplate db;

    /** V12까지 만들고: 101 구글 있는 휴면, 102 구글 없는 휴면, 103 활성, 104 구글 이메일 칸이 원래 빈 휴면 */
    @BeforeEach
    void v12WithDormantMembers(@Value("${spring.datasource.url}") String url, @Value("${spring.datasource.username}") String username,
                               @Value("${spring.datasource.password}") String password) {
        dataSource = new DriverManagerDataSource(url.replaceFirst("/jp_test\\?", "/jp_test_migration?"), username, password);
        db = new JdbcTemplate(dataSource);
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("jp_test_migration"); // 아래 clean이 다른 DB를 지우지 않게
        flyway(dataSource, "12").clean();
        flyway(dataSource, "12").migrate();
        db.update("INSERT INTO users (user_id, email, name, status, dormant_at) VALUES (101, NULL, NULL, 'DORMANT', '2026-01-02'),"
            + " (102, NULL, NULL, 'DORMANT', '2026-01-02'), (103, 'active@test.local', '활성', 'ACTIVE', NULL), (104, NULL, NULL, 'DORMANT', '2026-01-02')");
        db.update("INSERT INTO dormant_profiles (user_id, email, name, moved_at) VALUES (101, 'a@test.local', '가', '2026-01-02'),"
            + " (102, 'b@test.local', '나', '2026-01-02'), (104, 'd@test.local', '라', '2026-01-02')");
        db.update("INSERT INTO user_identities (user_id, provider, provider_subject, email_at_link, linked_at) VALUES (101, 'GOOGLE', 'sub-101', 'a@gmail.test', '2025-01-01'),"
            + " (103, 'GOOGLE', 'sub-103', 'active@gmail.test', '2025-01-01'), (104, 'GOOGLE', 'sub-104', NULL, '2025-01-01')");
    }

    @ParameterizedTest(name = "{0} 직후 중단, 연결 끊김={1}")
    @CsvSource({"ADD_COLUMN,false", "ADD_COLUMN,true", "COPY,false", "COPY,true", "CLEAR,false", "CLEAR,true"})
    @DisplayName("#333: V13이 어느 문장 뒤에 끊겨도 값은 원래 칸에 그대로이고, 다시 돌리면(실패 이력이 남았으면 repair 뒤) 끝까지 된다")
    void interruptedV13CanBeRunAgain(Step step, boolean connectionLost) {
        assertThatThrownBy(() -> flyway(new InterruptingDataSource(dataSource, step, connectionLost), "13").migrate());

        assertThat(state()).isEqualTo(BEFORE_V13);
        // 문장 오류면 Flyway가 실패 행을 남겨 repair가 필요하고, 연결이 끊기면(프로세스·DB 중단) 행이 없어 바로 다시 돌린다
        assertThat(db.queryForList("SELECT success FROM flyway_schema_history WHERE version = '13'", Boolean.class))
            .isEqualTo(connectionLost ? List.of() : List.of(false));

        if (!connectionLost) {
            flyway(dataSource, "13").repair();
        }
        assertThat(flyway(dataSource, "13").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(state()).isEqualTo(SEPARATED);
    }

    @Test
    @DisplayName("#333: 이미 끝난 V13을 이력 없이 다시 돌려도 옮겨 둔 구글 이메일을 빈 값으로 덮어쓰지 않는다")
    void runningV13TwiceKeepsValues() {
        flyway(dataSource, "13").migrate();
        db.update("DELETE FROM flyway_schema_history WHERE version = '13'");

        flyway(dataSource, "13").migrate();

        assertThat(state()).isEqualTo(SEPARATED);
    }

    @Test
    @DisplayName("#333: 코드를 되돌리기 전에 v13-rollback-data.sql → 값이 모두 원래 칸으로. V13을 모르는 예전 코드가 시작되고, 그 코드로 복원해도 구글 이메일이 남는다")
    void rollbackDataBeforeOldCode(@TempDir Path oldMigrations) throws IOException {
        flyway(dataSource, "13").migrate();

        run("sql/v13-rollback-data.sql");
        run("sql/v13-rollback-data.sql"); // 두 번 돌려도 같다

        assertThat(state()).isEqualTo(BEFORE_V13);
        for (Resource file : new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*.sql")) {
            // 예전 코드에는 V13뿐 아니라 그 뒤 파일도 없다. 뒤 파일이 남으면 Flyway가 V13을 "빠진 파일"로 보고 멈춘다
            if (Integer.parseInt(file.getFilename().replaceAll("^V(\\d+)__.*", "$1")) < 13) {
                Files.write(oldMigrations.resolve(file.getFilename()), file.getContentAsByteArray());
            }
        }
        Flyway oldCode = Flyway.configure().dataSource(dataSource).locations("filesystem:" + oldMigrations)
            .placeholders(Map.of("admin_email", "Owner@Test.local")).load();
        assertThat(oldCode.migrate().migrationsExecuted).isZero();
        // 예전 코드의 복원 (구글 이메일을 모름)
        db.update("DELETE FROM dormant_profiles WHERE user_id = 101");
        assertThat(db.queryForObject("SELECT email_at_link FROM user_identities WHERE user_id = 101", String.class)).isEqualTo("a@gmail.test");
    }

    @Test
    @DisplayName("#333: 되돌렸다가 새 코드를 다시 올릴 때 v13-forward-data.sql → V13은 이미 적용이라 다시 돌지 않으므로 이 SQL이 예전 코드가 휴면으로 바꾼 회원까지 옮긴다")
    void forwardDataAfterRollback() {
        flyway(dataSource, "13").migrate();
        run("sql/v13-rollback-data.sql");
        db.update("UPDATE users SET email = NULL, name = NULL, status = 'DORMANT', dormant_at = '2026-02-02' WHERE user_id = 103");
        db.update("INSERT INTO dormant_profiles (user_id, email, name, moved_at) VALUES (103, 'active@test.local', '활성', '2026-02-02')");
        assertThat(flyway(dataSource, "13").migrate().migrationsExecuted).isZero();

        run("sql/v13-forward-data.sql");
        run("sql/v13-forward-data.sql");

        assertThat(state()).isEqualTo("101:a@gmail.test/- 102:-/none 103:active@gmail.test/- 104:-/-");
    }

    // ------------------------------------------------------------------ 준비

    private enum Step {
        ADD_COLUMN, COPY, CLEAR;

        boolean matches(String sql) {
            String text = sql.replaceAll("(?m)^\\s*--.*$", "").strip();
            return switch (this) {
                case ADD_COLUMN -> text.startsWith("ALTER TABLE dormant_profiles") || text.startsWith("EXECUTE");
                case COPY -> text.startsWith("UPDATE dormant_profiles");
                case CLEAR -> text.startsWith("UPDATE user_identities");
            };
        }
    }

    /** 회원별 "분리 보관한 값/원래 칸". 빈 값은 '-', 구글 연결이 없으면 'none' */
    private String state() {
        boolean column = db.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
            + " AND table_name = 'dormant_profiles' AND column_name = 'google_email'", Integer.class) == 1;
        return String.join(" ", db.queryForList("SELECT CONCAT(u.user_id, ':', COALESCE(" + (column ? "d.google_email" : "NULL") + ", '-'), '/',"
            + " IF(i.user_id IS NULL, 'none', COALESCE(i.email_at_link, '-'))) FROM users u LEFT JOIN dormant_profiles d ON d.user_id = u.user_id"
            + " LEFT JOIN user_identities i ON i.user_id = u.user_id WHERE u.user_id > 100 ORDER BY u.user_id", String.class));
    }

    private void run(String script) {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new ClassPathResource(script));
        populator.setSqlScriptEncoding("UTF-8");
        populator.execute(dataSource);
    }

    private static Flyway flyway(DriverManagerDataSource dataSource, String target) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
            .placeholders(Map.of("admin_email", "Owner@Test.local")).cleanDisabled(false).target(target).load();
    }

    /** 정한 문장이 끝난 직후 한 번 오류를 낸다. connectionLost면 연결도 끊고 새 연결도 거절한다 (서버 프로세스가 죽은 것과 같음) */
    private static class InterruptingDataSource extends DriverManagerDataSource {

        private final Step step;
        private final boolean connectionLost;
        private boolean fired;

        InterruptingDataSource(DriverManagerDataSource target, Step step, boolean connectionLost) {
            super(target.getUrl(), target.getUsername(), target.getPassword());
            this.step = step;
            this.connectionLost = connectionLost;
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (fired && connectionLost) {
                throw new SQLException("중단된 프로세스");
            }
            Connection connection = super.getConnection();
            return proxy(Connection.class, (proxy, method, args) -> {
                Object result = invoke(connection, method, args);
                return method.getName().equals("createStatement") ? interrupting(connection, (Statement) result) : result;
            });
        }

        private Statement interrupting(Connection connection, Statement statement) {
            return proxy(Statement.class, (proxy, method, args) -> {
                Object result = invoke(statement, method, args);
                if (!fired && method.getName().startsWith("execute") && args != null && args[0] instanceof String sql && step.matches(sql)) {
                    fired = true;
                    if (connectionLost) {
                        connection.abort(Runnable::run);
                    }
                    throw new SQLException("시험용 중단: " + step);
                }
                return result;
            });
        }

        private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(V13RecoveryTest.class.getClassLoader(), new Class<?>[]{type}, handler));
        }
    }
}
