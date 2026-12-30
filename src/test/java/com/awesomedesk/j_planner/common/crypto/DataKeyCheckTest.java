package com.awesomedesk.j_planner.common.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import com.awesomedesk.j_planner.support.CapturedLogs;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

/** 틀린 암호화 키면 켜지지 않는다 — 읽어 볼 데이터가 없으면 켜진다 (#499). DB 없이 */
class DataKeyCheckTest {

    private static final String KEY = Base64.getEncoder().encodeToString("synthetic-data-key-right-32bytes".getBytes());
    private static final String OTHER = Base64.getEncoder().encodeToString("synthetic-data-key-wrong-32bytes".getBytes());

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DataCipher cipher = new DataCipher(KEY);

    @Test
    @DisplayName("일기·메모가 하나도 없는 새 DB는 켜진다")
    void emptyDatabase() {
        start(KEY).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("맞는 키면 켜진다")
    void rightKey() {
        stored("diaries", cipher.encrypt("합성 일기"), cipher.encrypt("합성 일기 2"));
        stored("memos", cipher.encrypt("합성 메모"));
        start(KEY).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("일기나 메모 한쪽에만 데이터가 있어도, 키가 틀리면 켜지지 않는다 — 이유만 말하고 키 값·내용은 없다")
    void wrongKey() {
        for (String table : List.of("diaries", "memos")) {
            stored("diaries");
            stored("memos");
            stored(table, cipher.encrypt("합성 비밀 내용"));
            start(OTHER).run(context -> {
                assertThat(context).hasFailed();
                Throwable cause = context.getStartupFailure();
                while (cause.getCause() != null) {
                    cause = cause.getCause();
                }
                assertThat(cause).isInstanceOf(IllegalStateException.class);
                assertThat(cause.getMessage()).contains("JP_DATA_KEY").doesNotContain(KEY, OTHER, "합성 비밀 내용");
            });
        }
    }

    @Test
    @DisplayName("몇 개만 손상됐으면(다른 값은 읽힘) 키는 맞으므로 켜지고, 오류 로그에 개수만 남는다")
    void someBroken() {
        stored("diaries", cipher.encrypt("합성 일기"), new byte[] {1, 2, 3});
        stored("memos", new DataCipher(OTHER).encrypt("다른 키로 쓴 합성 메모"));
        try (CapturedLogs logs = new CapturedLogs()) {
            new DataKeyCheck(jdbc, cipher).afterPropertiesSet();
            assertThat(logs.of(DataKeyCheck.class, Level.ERROR)).contains("2개").doesNotContain("합성", KEY);
        }
    }

    @Test
    @DisplayName("테이블을 만든 뒤(Flyway), 서버가 요청을 받기 전에 확인한다")
    void order() {
        assertThat(DataKeyCheck.class).hasAnnotation(DependsOnDatabaseInitialization.class);
        stored("memos", cipher.encrypt("합성 메모"));
        assertThatThrownBy(() -> new DataKeyCheck(jdbc, new DataCipher(OTHER)).afterPropertiesSet()).isInstanceOf(IllegalStateException.class);
    }

    private ApplicationContextRunner start(String key) {
        return new ApplicationContextRunner()
            .withPropertyValues("app.crypto.data-key=" + key)
            .withBean(JdbcTemplate.class, () -> jdbc)
            .withUserConfiguration(DataCipher.class, DataKeyCheck.class);
    }

    private void stored(String table, byte[]... values) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            rows.add(Map.of("id", (long) i, "value", values[i]));
        }
        when(jdbc.queryForList(contains("content_enc AS value FROM " + table + " "))).thenReturn(rows);
    }
}
