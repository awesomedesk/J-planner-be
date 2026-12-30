package com.awesomedesk.j_planner.config;

import com.awesomedesk.j_planner.common.log.ErrorSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 정해진 시각에 도는 작업({@code @Scheduled}) 설정.
 * 작업이 스스로 잡지 못한 예외를 스프링 기본 처리기는 메시지째 찍는다 — 메시지를 뺀 요약과 발생 위치만 남긴다 (US-44, #333).
 * 기본 처리기처럼 예외를 여기서 끝내므로 다음 회차는 계속 돈다.
 */
@Slf4j
@Configuration
public class SchedulingConfig {

    @Bean
    ThreadPoolTaskSchedulerCustomizer safeJobErrorLog() {
        return scheduler -> scheduler.setErrorHandler(e -> log.error("정해진 작업 실패 — 다음 회차에 다시", ErrorSummary.safe(e)));
    }
}
