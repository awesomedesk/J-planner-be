package com.awesomedesk.j_planner.api.v1.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import com.awesomedesk.j_planner.api.v1.auth.AuthTokenCleaner;
import com.awesomedesk.j_planner.api.v1.auth.HibpBreachedPasswords;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import com.awesomedesk.j_planner.common.mail.MailDeliveryException;
import com.awesomedesk.j_planner.api.v1.me.AccountDeletionService;
import com.awesomedesk.j_planner.config.SchedulingConfig;
import com.awesomedesk.j_planner.support.CapturedLogs;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 정리 작업·계정 메일·바깥 서비스 실패 로그에 예외 원문이 남지 않고, 실패 뒤 동작(다음 회차·다음 회원·막지 않음)은 그대로다 (US-44, #333).
 * 합성 값과 가짜 객체만 쓴다 — DB·메일·네트워크 없음.
 */
class JobAndMailErrorLogTest {

    private static final String EMAIL = "kim.synthetic@example.com";
    private static final String LINK = "https://jp.example.com/x?token=SyntheticTokenValue123";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-25T00:00:00Z"), ZoneId.of("Asia/Seoul"));

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private CapturedLogs logs;

    @BeforeEach
    void watchLogs() {
        logs = new CapturedLogs();
    }

    @AfterEach
    void stop() {
        logs.close();
    }

    private static RuntimeException dbError() {
        return new UncategorizedSQLException("delete", "DELETE … '" + EMAIL + "'", new SQLException("bad value '" + EMAIL + "'", "HY000", 1205));
    }

    private void assertClean() {
        assertThat(logs.all()).doesNotContain(EMAIL, "kim.synthetic", "SyntheticTokenValue123");
    }

    @Test
    @DisplayName("만료 메일 링크 정리 실패: 작업명·종류·오류 번호·위치만, 실패 지표를 세고 다음 회차에 다시 지운다")
    void authTokenCleaner() {
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(dbError()).thenReturn(3);
        when(jdbc.queryForMap(anyString(), any(Object[].class))).thenReturn(Map.of("n", 0L));
        AuthTokenCleaner cleaner = new AuthTokenCleaner(jdbc, CLOCK, registry);

        assertThat(cleaner.deleteExpired()).isZero();
        assertClean();
        assertThat(logs.of(AuthTokenCleaner.class, Level.ERROR))
            .contains("만료 메일 링크 정리 실패", "UncategorizedSQLException", "HY000", "1205", "AuthTokenCleaner.java:");
        assertThat(registry.counter("jp.retention.failures", "job", "auth-tokens").count()).isEqualTo(1);

        assertThat(cleaner.deleteExpired()).isEqualTo(3);
    }

    @Test
    @DisplayName("지운 작성 데이터 정리·검출 실패: 표 이름·종류·오류 번호만, 나머지 표는 계속한다")
    void deletedContentPurger() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenThrow(dbError());
        when(jdbc.queryForList(anyString(), eq(Long.class), any(Object[].class))).thenThrow(dbError());
        for (boolean dryRun : new boolean[] {true, false}) {
            new DeletedContentPurger(jdbc, CLOCK, registry, mock(PlatformTransactionManager.class), true, dryRun, 30).purge();
        }

        assertClean();
        assertThat(logs.of(DeletedContentPurger.class, Level.ERROR))
            .contains("검출 실패", "정리 실패", "todos", "categories", "UncategorizedSQLException", "1205");
    }

    @Test
    @DisplayName("휴면 안내 메일 실패: 가린 이메일·종류·위치만, 안내 기록을 남기지 않고 다음 회원으로 넘어간다")
    void dormantNotice() {
        AuthMailer mailer = mock(AuthMailer.class);
        doThrow(new IllegalStateException("550 " + EMAIL + " " + LINK, new RuntimeException(EMAIL)))
            .when(mailer).sendDormantNotice(eq(EMAIL), any(), any(), any());
        LocalDateTime base = LocalDateTime.of(2025, 9, 1, 0, 0);
        when(jdbc.queryForList(contains("SELECT user_id, email, name"), any(Object[].class))).thenReturn(List.of(
            Map.of("user_id", 1L, "email", EMAIL, "name", "김합성", "base", base),
            Map.of("user_id", 2L, "email", "lee@example.com", "name", "이합성", "base", base)));
        dormancy(mailer).run();

        assertClean();
        assertThat(logs.of(DormantAccounts.class, Level.ERROR)).contains("휴면 안내 메일 실패", "IllegalStateException", "DormantAccounts.java:");
        verify(mailer, times(2)).sendDormantNotice(any(), any(), any(), any());
        verify(jdbc, never()).update(contains("dormant_notice_sent_at = ?"), any(), eq(1L), any());
        verify(jdbc).update(contains("dormant_notice_sent_at = ?"), any(), eq(2L), any());
    }

    @Test
    @DisplayName("메일 실패 예외(MailDeliveryException)는 메일 종류와 원인 종류가 계속 남는다")
    void mailTypeStays() {
        AuthMailer mailer = mock(AuthMailer.class);
        doThrow(new MailDeliveryException("NOTICE", IllegalStateException.class)).when(mailer).sendDormantNotice(any(), any(), any(), any());
        when(jdbc.queryForList(contains("SELECT user_id, email, name"), any(Object[].class))).thenReturn(List.of(
            Map.of("user_id", 1L, "email", EMAIL, "name", "김합성", "base", LocalDateTime.of(2025, 9, 1, 0, 0))));
        dormancy(mailer).run();

        assertThat(logs.of(DormantAccounts.class, Level.ERROR)).contains("MailDeliveryException", "NOTICE", "IllegalStateException");
    }

    private DormantAccounts dormancy(AuthMailer mailer) {
        return new DormantAccounts(jdbc, mock(TransactionTemplate.class), mock(DeviceSessions.class), mock(AccountDeletionService.class),
            mock(AuditLogger.class), mailer, CLOCK, "https://jp.example.com");
    }

    @Test
    @DisplayName("유출 비밀번호 확인 실패: 요청 주소(비밀번호 해시 앞 5글자)가 남지 않고, 예전처럼 막지 않는다")
    void breachedPasswordCheck() {
        String[] asked = new String[1];
        HibpBreachedPasswords hibp = new HibpBreachedPasswords(prefix -> {
            asked[0] = prefix;
            throw new IllegalStateException("I/O error on GET \"https://hibp.example.com/range/" + prefix + "\"");
        });

        assertThat(hibp.isBreached("synthetic password value")).isFalse();
        assertThat(logs.all()).doesNotContain(asked[0]);
        assertThat(logs.of(HibpBreachedPasswords.class, Level.WARN)).contains("HIBP", "IllegalStateException");
    }

    @Configuration
    @EnableScheduling
    static class JobConfig {

        static final CountDownLatch RUNS = new CountDownLatch(2);

        @Bean
        SyntheticJob syntheticJob() {
            return new SyntheticJob();
        }
    }

    static class SyntheticJob {

        @Scheduled(fixedDelay = 10)
        public void run() {
            JobConfig.RUNS.countDown();
            throw dbError();
        }
    }

    @Test
    @DisplayName("작업이 스스로 잡지 못한 예외: 스프링이 원문을 찍지 않고 종류·오류 번호·위치만 남기며, 다음 회차는 계속 돈다")
    void uncaughtInScheduledJob() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
            .withUserConfiguration(SchedulingConfig.class, JobConfig.class)
            .run(context -> {
                assertThat(JobConfig.RUNS.await(5, TimeUnit.SECONDS)).isTrue();
                context.close(); // 돌던 회차가 끝난 뒤 본다
                assertClean();
                assertThat(logs.of(SchedulingConfig.class, Level.ERROR))
                    .contains("UncategorizedSQLException", "1205", "SyntheticJob.run(JobAndMailErrorLogTest.java:");
            });
        assertThatCode(this::assertClean).doesNotThrowAnyException();
    }
}
