package com.awesomedesk.j_planner.common.audit;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.jdbc.core.JdbcTemplate;

/** 1년 지난 감사 기록 정리 (D-144, #508) — 아직 아무것도 하지 않는다 */
public class AuditLogPurger {

    public AuditLogPurger(JdbcTemplate jdbc, Clock clock, MeterRegistry registry, boolean enabled, boolean dryRun) {
    }

    public int purge() {
        return -1;
    }
}
