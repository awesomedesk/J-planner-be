package com.awesomedesk.j_planner.api.v1.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.api.v1.user.MemberEmails;
import com.awesomedesk.j_planner.api.v1.user.MemberLock;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.Reauthentication;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import com.awesomedesk.j_planner.common.net.ClientIp;
import com.awesomedesk.j_planner.common.ratelimit.RateLimits;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 이메일 변경 완료 = 이메일 바뀜 + 모든 기기 로그아웃 + EMAIL_CHANGED (D-146, #333). 하나라도 실패하면 이메일은 그대로, 완료 기록도 없다.
 * DB 없이: 쓰기를 트랜잭션별로 모았다가 커밋한 것만 남기는 {@link FakeDb}로, {@code @Transactional}의 전파 방식까지 실제처럼 본다.
 * 실제 MySQL의 롤백과 Redis 세션은 격리 검수(#492 뒤)에서 확인한다.
 */
class EmailChangeCompletionTest {

    private static final long USER = 7;
    private static final String NEW = "new.synthetic@example.com";
    private static final LocalDateTime REQUESTED = LocalDateTime.of(2026, 9, 25, 8, 0);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-25T00:00:00Z"), ZoneId.of("Asia/Seoul"));

    private final FakeDb db = new FakeDb();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DeviceSessions sessions = mock(DeviceSessions.class);

    @BeforeEach
    void rows() {
        Map<String, Object> member = new HashMap<>();
        member.put("suspended_at", null);
        member.put("updated_at", REQUESTED);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(call -> call.<String>getArgument(0).contains("FROM users")
            ? List.of(member)
            : List.of(Map.of("new_email", NEW, "created_at", REQUESTED)));
        when(jdbc.queryForList(anyString(), eq(Long.class), any(Object[].class))).thenReturn(List.of(USER));
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> {
            Object[] all = call.getArguments();
            return db.write(call.getArgument(0), Arrays.asList(all).subList(1, all.length));
        });
    }

    @Test
    @DisplayName("정상: 이메일이 바뀌고 모든 기기 로그아웃, EMAIL_CHANGED 한 건 — 주소는 넣지 않는다")
    void completed() {
        verifyLink();

        assertThat(db.saved("UPDATE users SET email")).hasSize(1);
        assertThat(db.saved("INSERT INTO audit_logs")).singleElement().asString().contains("EMAIL_CHANGED").doesNotContain("synthetic");
        verify(sessions).endAll(eq(USER), any());
    }

    @Test
    @DisplayName("로그아웃(Redis) 실패: 오류를 그대로 알리고, 이메일·링크는 그대로, 완료 기록 없음")
    void logoutFails() {
        doThrow(new IllegalStateException("synthetic redis failure")).when(sessions).endAll(anyLong(), any());

        assertThatThrownBy(this::verifyLink).isInstanceOf(IllegalStateException.class);

        assertThat(db.saved).isEmpty();
    }

    @Test
    @DisplayName("완료 기록 저장 실패: 오류를 그대로 알리고, 이메일·링크는 그대로, 로그아웃도 하지 않는다")
    void auditFails() {
        db.failOn = "INSERT INTO audit_logs";

        assertThatThrownBy(this::verifyLink).isInstanceOf(IllegalStateException.class);

        assertThat(db.saved).isEmpty();
        verify(sessions, never()).endAll(anyLong(), any());
    }

    @Test
    @DisplayName("이메일 저장 확정(커밋) 실패: 오류를 그대로 알리고, 거짓 완료 기록이 남지 않는다")
    void commitFails() {
        db.failCommitOf = "UPDATE users SET email";

        assertThatThrownBy(this::verifyLink).isInstanceOf(IllegalStateException.class);

        assertThat(db.saved).isEmpty();
    }

    private void verifyLink() {
        AuditLogger target = new AuditLogger(jdbc, new ClientIp(List.of()), JsonMapper.builder().build(), CLOCK, mock(SecurityMetrics.class));
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(db, new AnnotationTransactionAttributeSource()));
        new EmailChangeService(jdbc, mock(MemberEmails.class), new ClientIp(List.of()), mock(Reauthentication.class), mock(LoginMethods.class),
            mock(RateLimits.class), mock(AuthMailer.class), sessions, (AuditLogger) proxy.getProxy(), new TransactionTemplate(db), new MemberLock(jdbc),
            CLOCK, "http://localhost:3000").verify(new TokenRequest("some-token"), new MockHttpServletRequest());
    }

    /** 트랜잭션마다 쓰기를 모았다가 커밋하면 {@link #saved}로 옮기고, 롤백하면 버린다 */
    private static class FakeDb extends AbstractPlatformTransactionManager {

        final List<String> saved = new ArrayList<>();
        String failOn;
        String failCommitOf;
        private List<String> open; // 지금 트랜잭션의 쓰기. null = 트랜잭션 없음(바로 저장)

        int write(String sql, List<Object> values) {
            if (failOn != null && sql.contains(failOn)) {
                throw new IllegalStateException("synthetic write failure");
            }
            (open == null ? saved : open).add(sql + " " + values);
            return 1;
        }

        List<String> saved(String sql) {
            return saved.stream().filter(row -> row.contains(sql)).toList();
        }

        @Override
        protected Object doGetTransaction() {
            return this;
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return open != null;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            open = new ArrayList<>();
        }

        @Override
        protected Object doSuspend(Object transaction) {
            List<String> suspended = open;
            open = null;
            return suspended;
        }

        @Override
        @SuppressWarnings("unchecked")
        protected void doResume(Object transaction, Object suspended) {
            open = (List<String>) suspended;
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            if (failCommitOf != null && open.stream().anyMatch(row -> row.contains(failCommitOf))) {
                throw new IllegalStateException("synthetic commit failure");
            }
            saved.addAll(open);
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            open.clear();
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) {
            // 바깥 트랜잭션이 예외를 받아 되돌린다
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            open = null;
        }
    }
}
