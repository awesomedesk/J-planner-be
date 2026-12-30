package com.awesomedesk.j_planner.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import com.awesomedesk.j_planner.support.CapturedLogs;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.scheduling.annotation.Scheduled;

/** 1년 지난 감사 기록 정리 작업 (D-144, #508). 가짜 DB — 실제 MySQL의 프로시저 확인은 ops/qa-env/qa-env.sh test */
class AuditLogPurgerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-25T00:00:00Z"), ZoneId.of("Asia/Seoul")); // 09:00 KST
    private static final LocalDateTime CUTOFF = LocalDateTime.of(2025, 9, 25, 9, 0);

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private AuditLogPurger purger; // 지표는 약한 참조라 작업이 살아 있어야 읽힌다 (서버에서는 빈)

    @Test
    @DisplayName("꺼져 있으면(기본) DB에 아무것도 묻지 않는다")
    void off() {
        assertThat(purger(false, false).purge()).isZero();
        verifyNoInteractions(jdbc);
    }

    @Test
    @DisplayName("1,000행씩 프로시저를 부르고, 덜 지워지면 멈춘다 — 기간·시각은 넘기지 않는다")
    void batches() {
        when(jdbc.queryForObject("CALL purge_old_audit_logs()", Integer.class)).thenReturn(1000, 1000, 7);
        left(0, null);
        assertThat(purger(true, false).purge()).isEqualTo(2007);
        verify(jdbc, times(3)).queryForObject("CALL purge_old_audit_logs()", Integer.class);
        assertThat(registry.counter("jp.retention.deleted", "table", "audit_logs").count()).isEqualTo(2007);
        assertThat(gauge("jp.retention.last.success", "job", "audit-logs")).isEqualTo(CLOCK.instant().getEpochSecond());
    }

    @Test
    @DisplayName("하루 최대 5만 행 — 남으면 다음 날, 밀린 개수와 기간을 지표로")
    void dailyLimit() {
        when(jdbc.queryForObject("CALL purge_old_audit_logs()", Integer.class)).thenReturn(1000);
        left(123, CUTOFF.minusDays(4));
        assertThat(purger(true, false).purge()).isEqualTo(50_000);
        verify(jdbc, times(50)).queryForObject("CALL purge_old_audit_logs()", Integer.class);
        assertThat(gauge("jp.retention.overdue.rows", "table", "audit_logs")).isEqualTo(123);
        assertThat(gauge("jp.retention.oldest.overdue.age.seconds", "table", "audit_logs")).isEqualTo(4 * 86400);
        assertThat(gauge("jp.retention.oldest.row.timestamp.seconds", "table", "audit_logs"))
            .isEqualTo(CUTOFF.minusDays(4).atZone(ZoneId.of("Asia/Seoul")).toEpochSecond());
    }

    @Test
    @DisplayName("개수만 세기: 대상 개수를 남기고 프로시저를 부르지 않는다")
    void dryRun() {
        left(42, CUTOFF.minusDays(1));
        try (CapturedLogs logs = new CapturedLogs()) {
            assertThat(purger(true, true).purge()).isZero();
            assertThat(logs.of(AuditLogPurger.class, Level.INFO)).contains("42", "지우지 않음");
        }
        verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class));
        assertThat(gauge("jp.retention.overdue.rows", "table", "audit_logs")).isEqualTo(42);
    }

    @Test
    @DisplayName("실행 권한이 없으면(사고로 멈춤·설치 전) 실패를 세고 한 번만 시도한 뒤 끝난다 — 예외 원문은 로그에 없고, 지금까지 지운 수와 밀린 지표는 남는다")
    void failure() {
        when(jdbc.queryForObject("CALL purge_old_audit_logs()", Integer.class)).thenReturn(1000)
            .thenThrow(new UncategorizedSQLException("call", "CALL", new SQLException("synthetic-message", "42000", 1370)));
        left(5, CUTOFF.minusDays(1));
        try (CapturedLogs logs = new CapturedLogs()) {
            assertThat(purger(true, false).purge()).isEqualTo(1000);
            assertThat(logs.of(AuditLogPurger.class, Level.ERROR)).contains("1370").doesNotContain("synthetic-message");
        }
        verify(jdbc, times(2)).queryForObject("CALL purge_old_audit_logs()", Integer.class);
        assertThat(registry.counter("jp.retention.failures", "job", "audit-logs").count()).isEqualTo(1);
        assertThat(gauge("jp.retention.last.success", "job", "audit-logs")).isZero();
        assertThat(gauge("jp.retention.overdue.rows", "table", "audit_logs")).isEqualTo(5);
    }

    @Test
    @DisplayName("켜져 있고 실제로 지우면 jp.retention.active{job=audit-logs}가 1, 꺼짐·개수만 세기는 0 — 앱이 켜질 때 바로 (#512)")
    void activeGauge() {
        for (boolean enabled : new boolean[] {true, false}) {
            for (boolean dryRun : new boolean[] {true, false}) {
                registry.clear();
                purger(enabled, dryRun); // 회차를 돌리지 않는다
                assertThat(gauge("jp.retention.active", "job", "audit-logs")).as("enabled=%s dry-run=%s", enabled, dryRun)
                    .isEqualTo(enabled && !dryRun ? 1 : 0);
            }
        }
        verifyNoInteractions(jdbc);
    }

    @Test
    @DisplayName("매일 05:10 KST. 기본·로컬·운영은 꺼짐, 테스트 서버는 개수만 세기")
    void settings() throws Exception {
        Scheduled schedule = AuditLogPurger.class.getMethod("purge").getAnnotation(Scheduled.class);
        assertThat(schedule.cron()).contains("0 10 5 * * *");
        assertThat(schedule.zone()).isEqualTo("Asia/Seoul");
        assertThat(yaml("application.yml")).containsEntry("app.retention.audit-logs.enabled", false);
        assertThat(yaml("profile/application-local.yml")).doesNotContainKey("app.retention.audit-logs.enabled");
        assertThat(yaml("profile/application-tst.yml")).containsEntry("app.retention.audit-logs.enabled", true)
            .containsEntry("app.retention.audit-logs.dry-run", true);
        assertThat(yaml("profile/application-prd.yml")).containsEntry("app.retention.audit-logs.enabled", "${JP_AUDIT_LOG_PURGE_ENABLED:false}")
            .containsEntry("app.retention.audit-logs.dry-run", "${JP_AUDIT_LOG_PURGE_DRY_RUN:false}");
    }

    private AuditLogPurger purger(boolean enabled, boolean dryRun) {
        return purger = new AuditLogPurger(jdbc, CLOCK, registry, enabled, dryRun);
    }

    private void left(long rows, LocalDateTime oldest) {
        Map<String, Object> row = new HashMap<>();
        row.put("n", rows);
        row.put("oldest", oldest);
        when(jdbc.queryForMap(contains("FROM audit_logs WHERE created_at < ?"), any(Object[].class))).thenReturn(row);
        when(jdbc.queryForObject("SELECT MIN(created_at) FROM audit_logs", LocalDateTime.class)).thenReturn(oldest);
    }

    private double gauge(String name, String tag, String value) {
        return registry.get(name).tag(tag, value).gauge().value();
    }

    private static Map<Object, Object> yaml(String file) throws Exception {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new ByteArrayResource(Files.readAllBytes(Path.of("src/main/resources", file))));
        return factory.getObject();
    }
}
