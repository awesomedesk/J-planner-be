package com.awesomedesk.j_planner.common.aop.logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import java.sql.SQLIntegrityConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.DuplicateKeyException;

/** 컨트롤러·서비스가 던진 예외를 적을 때 메시지(입력값이 섞인다)는 빼고 종류·코드만 적는다 (#333) */
class LoggerAspectErrorLogTest {

    private static final String EMAIL = "kim.synthetic@example.com";

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(LoggerAspect.class);

    static class SyntheticService {

        void fail(RuntimeException e) {
            throw e;
        }
    }

    @BeforeEach
    void watchLogs() {
        logger.setLevel(Level.TRACE);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        logger.detachAppender(logs);
        logger.setLevel(null);
    }

    @Test
    @DisplayName("DB 중복 오류: 이메일 없이 예외 종류·오류 번호·키 이름만, 예외는 그대로 다시 던진다")
    void duplicateKey() {
        String message = "Duplicate entry '" + EMAIL + "' for key 'users.uk_users_email'";
        var error = new DuplicateKeyException(message, new SQLIntegrityConstraintViolationException(message, "23000", 1062));

        assertThat(warnFor(error)).contains("SyntheticService", "fail", "DuplicateKeyException", "1062", "users.uk_users_email")
            .doesNotContain(EMAIL, "Duplicate entry");
    }

    @Test
    @DisplayName("ApiException: 응답 문구(카테고리 이름 등) 없이 오류 코드만")
    void apiException() {
        var error = new ApiException(ErrorCode.CATEGORY_NAME_DUPLICATED, "같은 이름의 카테고리가 이미 있습니다: 비밀모임");

        assertThat(warnFor(error)).contains("ApiException", "CATEGORY_NAME_DUPLICATED").doesNotContain("비밀모임");
    }

    @Test
    @DisplayName("그 밖의 예외: 메시지 없이 예외 종류만")
    void otherException() {
        assertThat(warnFor(new IllegalStateException("값: " + EMAIL))).contains("IllegalStateException").doesNotContain(EMAIL);
    }

    private String warnFor(RuntimeException error) {
        AspectJProxyFactory factory = new AspectJProxyFactory(new SyntheticService());
        factory.addAspect(new LoggerAspect());
        SyntheticService service = factory.getProxy();
        assertThatThrownBy(() -> service.fail(error)).isSameAs(error);
        return logs.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).findFirst().orElseThrow();
    }
}
