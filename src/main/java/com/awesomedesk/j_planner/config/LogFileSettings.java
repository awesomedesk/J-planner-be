package com.awesomedesk.j_planner.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * 파일 로그 보관 일수 확인 (#493). 실제로 지우는 것은 logback-spring.xml이고, 여기서는 잘못된 값이면 서버가 켜지지 않게 한다 —
 * logback은 0을 "지우지 않음"으로 받아들인다.
 */
@Configuration
public class LogFileSettings {

    public LogFileSettings(@Value("${app.log.file.retention-days}") int retentionDays) {
        if (retentionDays < 1) {
            throw new IllegalStateException("JP_LOG_RETENTION_DAYS는 1 이상이어야 합니다: " + retentionDays);
        }
    }
}
