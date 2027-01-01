package com.awesomedesk.j_planner.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.EndedSessions;
import com.awesomedesk.j_planner.common.auth.SessionStoreErrors;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.data.redis.RedisIndexedSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;

/**
 * 실제 {@link SessionConfig}(Redis 세션 저장소)에도 {@link SessionStoreErrors}가 걸리고 세션 설정이 그대로 만들어지는지 (#333).
 * Redis에 붙지 않는다 — 연결은 예외만 던지는 가짜이고, 만료 알림 수신기는 뺀다.
 */
class SessionStoreErrorsWiringTest {

    private static final String VALUE = "kim.synthetic@example.com";

    private final RedisConnectionFactory redis = mock(RedisConnectionFactory.class);

    @Test
    @DisplayName("Redis 저장소의 읽기·찾기·저장·삭제 실패: 원문 없는 예외로 전달되고 종류·발생 위치는 남는다")
    void redisRepositoryIsCovered() {
        when(redis.getConnection()).thenThrow(new RedisConnectionFailureException("연결 실패 " + VALUE, new IllegalStateException(VALUE)));
        new WebApplicationContextRunner()
            .withInitializer(context -> context.addBeanFactoryPostProcessor((BeanFactoryPostProcessor) factory ->
                ((BeanDefinitionRegistry) factory).removeBeanDefinition("springSessionRedisMessageListenerContainer")))
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class))
            .withBean(RedisConnectionFactory.class, () -> redis)
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(DeviceSessions.class, () -> mock(DeviceSessions.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(SessionConfig.class, SessionStoreErrors.class, EndedSessions.class)
            .run(context -> {
                assertThat(context).hasNotFailed().hasSingleBean(SessionRepositoryFilter.class).hasSingleBean(FindByIndexNameSessionRepository.class);
                RedisIndexedSessionRepository sessions = context.getBean(RedisIndexedSessionRepository.class);

                assertSafe(catchThrowable(() -> sessions.findById("synthetic")));
                assertSafe(catchThrowable(() -> sessions.findByPrincipalName("1")));
                assertSafe(catchThrowable(() -> sessions.deleteById("synthetic")));
                assertSafe(catchThrowable(() -> sessions.save(sessions.createSession())));
            });
    }

    private static void assertSafe(Throwable out) {
        assertThat(out).isNotNull();
        StringWriter text = new StringWriter();
        out.printStackTrace(new PrintWriter(text));
        assertThat(text.toString()).doesNotContain(VALUE).contains("RedisConnectionFailureException", "RedisIndexedSessionRepository.java:");
    }
}
