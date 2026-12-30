package com.awesomedesk.j_planner.common.audit;

import com.awesomedesk.j_planner.common.log.ErrorSummary;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 1년 지난 감사 기록({@code audit_logs})을 매일 지운다 (D-144, #508).
 * <ul>
 *   <li>앱 DB 계정에는 삭제 권한이 없다 — DB의 프로시저 {@code purge_old_audit_logs}({@code db/grants/40-audit-purge.sql})만 부른다.
 *       기간(1년)과 시각은 프로시저가 정하고 여기서 넘기지 않는다</li>
 *   <li>한 번에 최대 {@value #BATCH}행, 하루 최대 {@value #MAX_BATCHES}번(5만 행). 남으면 다음 날</li>
 *   <li>{@code app.retention.audit-logs.enabled}: 기본 false. prd는 대표님 승인 뒤 {@code JP_AUDIT_LOG_PURGE_ENABLED=true}</li>
 *   <li>{@code app.retention.audit-logs.dry-run=true}면 개수만 센다 (tst)</li>
 *   <li>사고 때는 DB에서 실행 권한을 거둬 멈춘다 → 여기서는 실패로 남는다 ({@code db/grants/README.md})</li>
 * </ul>
 */
@Slf4j
@Component
public class AuditLogPurger {

    private static final String JOB = "audit-logs";
    /** 프로시저의 LIMIT과 같은 값 — 이보다 적게 지웠으면 더 없다 */
    static final int BATCH = 1000;
    static final int MAX_BATCHES = 50;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final boolean enabled;
    private final boolean dryRun;
    private final Counter deleted;
    private final Counter failures;
    private final AtomicLong overdueRows;
    private final AtomicLong oldestOverdueSeconds;
    private final AtomicLong oldestRow;
    private final AtomicLong lastSuccess;

    public AuditLogPurger(JdbcTemplate jdbc, Clock clock, MeterRegistry registry,
                          @Value("${app.retention.audit-logs.enabled:false}") boolean enabled,
                          @Value("${app.retention.audit-logs.dry-run:false}") boolean dryRun) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.enabled = enabled;
        this.dryRun = dryRun;
        Tags table = Tags.of("table", "audit_logs");
        this.deleted = registry.counter("jp.retention.deleted", table);
        this.failures = registry.counter("jp.retention.failures", "job", JOB);
        this.overdueRows = registry.gauge("jp.retention.overdue.rows", table, new AtomicLong());
        this.oldestOverdueSeconds = registry.gauge("jp.retention.oldest.overdue.age.seconds", table, new AtomicLong());
        this.oldestRow = registry.gauge("jp.retention.oldest.row.timestamp.seconds", table, new AtomicLong()); // 0 = 기록 없음·아직 안 봄
        this.lastSuccess = registry.gauge("jp.retention.last.success", Tags.of("job", JOB), new AtomicLong());
        // 실제로 지우는 서버만 1. 앱이 켜질 때 바로 보인다 — 알림이 꺼진 서버·개수만 세는 서버를 거른다 (#512)
        int active = enabled && !dryRun ? 1 : 0;
        Gauge.builder("jp.retention.active", () -> active).tag("job", JOB).register(registry);
    }

    /** 매일 05:10 KST (휴면 04:10, 지운 작성 데이터 04:40 뒤). 시각 설정은 격리 검수(qa-env.sh)용 */
    @Scheduled(cron = "${app.retention.audit-logs.cron:0 10 5 * * *}", zone = "Asia/Seoul")
    public int purge() {
        if (!enabled) {
            return 0;
        }
        int total = 0;
        boolean failed = false;
        try {
            for (int i = 0; !dryRun && i < MAX_BATCHES; i++) {
                Integer n = jdbc.queryForObject("CALL purge_old_audit_logs()", Integer.class);
                total += n == null ? 0 : n;
                if (n == null || n < BATCH) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            failed = true;
            log.error("1년 지난 감사 기록 정리 실패 — 다음 회차에 다시 (이번에 {}건 지움). 실행 권한 없음(1370)이면 설치 전이거나 사고로 멈춘 것", total,
                ErrorSummary.safe(e));
        }
        deleted.increment(total);
        try {
            updateGauges();
        } catch (RuntimeException e) {
            failed = true;
            log.error("1년 지난 감사 기록을 세지 못함 — 다음 회차에 다시", ErrorSummary.safe(e));
        }
        if (failed) {
            failures.increment();
        } else {
            lastSuccess.set(clock.instant().getEpochSecond());
        }
        if (dryRun && !failed) {
            log.info("1년 지난 감사 기록 개수만 세기 — 지우지 않음: {}건", overdueRows.get());
        } else if (total > 0) {
            log.info("1년 지난 감사 기록 {}건 지움, 남은 대상 {}건", total, overdueRows.get());
        }
        return total;
    }

    private void updateGauges() {
        LocalDateTime cutoff = LocalDateTime.now(clock).withNano(0).minusYears(1);
        Map<String, Object> left = jdbc.queryForMap("SELECT COUNT(*) AS n, MIN(created_at) AS oldest FROM audit_logs WHERE created_at < ?", cutoff);
        LocalDateTime overdue = (LocalDateTime) left.get("oldest");
        overdueRows.set(((Number) left.get("n")).longValue());
        oldestOverdueSeconds.set(overdue == null ? 0 : Duration.between(overdue, cutoff).toSeconds());
        LocalDateTime oldest = jdbc.queryForObject("SELECT MIN(created_at) FROM audit_logs", LocalDateTime.class);
        oldestRow.set(oldest == null ? 0 : oldest.atZone(clock.getZone()).toEpochSecond());
    }
}
