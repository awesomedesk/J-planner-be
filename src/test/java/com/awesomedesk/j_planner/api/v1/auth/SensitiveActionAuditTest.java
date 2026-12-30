package com.awesomedesk.j_planner.api.v1.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.api.v1.user.MemberEmails;
import com.awesomedesk.j_planner.api.v1.user.MemberLock;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.Reauthentication;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import com.awesomedesk.j_planner.common.net.ClientIp;
import com.awesomedesk.j_planner.common.ratelimit.RateLimits;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 재인증 실패와 이메일 변경 신청이 audit_logs에 남고, 이메일·비밀번호는 들어가지 않는다 (#499, DB 없이 가짜 객체) */
class SensitiveActionAuditTest {

    private static final long USER = 7;
    private static final String OLD = "kim.synthetic@example.com";
    private static final String NEW = "new.synthetic@example.com";
    private static final String WRONG = "wrong-password-synthetic";

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcTemplate auditJdbc = mock(JdbcTemplate.class);
    private final SecurityMetrics metrics = mock(SecurityMetrics.class);
    private final Reauthentication reauthentication = mock(Reauthentication.class);
    private final DeviceSessions sessions = mock(DeviceSessions.class);
    private final AuthMailer mailer = mock(AuthMailer.class);
    private final AuditLogger audit = new AuditLogger(auditJdbc, new ClientIp(List.of()), JsonMapper.builder().build(), Clock.systemDefaultZone(), metrics);

    @BeforeEach
    void member() {
        when(jdbc.query(anyString(), any(ResultSetExtractor.class), any(Object[].class))).thenReturn(OLD);
        when(jdbc.queryForMap(anyString(), any(Object[].class))).thenReturn(new HashMap<>(Map.of("email", OLD, "name", "김")));
        when(sessions.isAlive(any())).thenReturn(true);
    }

    @Test
    @DisplayName("재인증 비밀번호가 틀리면 REAUTH_FAILED {method: PASSWORD} — 로그인 실패 지표는 늘리지 않는다")
    void wrongReauthPassword() {
        ReauthService service = new ReauthService(jdbc, mock(PasswordCredentials.class), mock(PasswordVerifier.class), mock(LoginRateLimiter.class),
            reauthentication, audit);

        assertThatThrownBy(() -> service.reauth(USER, WRONG, new MockHttpServletRequest()))
            .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.REAUTH_FAILED));

        assertThat(recorded()).contains(USER, "REAUTH_FAILED", "{\"method\":\"PASSWORD\"}").doesNotContain(OLD, WRONG);
        verifyNoInteractions(metrics);
        verify(reauthentication, never()).mark(any());
    }

    @Test
    @DisplayName("이메일 변경을 신청하면 EMAIL_CHANGE_REQUESTED — 새 주소·지금 주소·토큰은 넣지 않는다")
    void emailChangeRequested() {
        emailChange().request(USER, NEW, new MockHttpServletRequest());

        List<Object> row = recorded();
        assertThat(row).contains(USER, "EMAIL_CHANGE_REQUESTED");
        assertThat(row.toString()).doesNotContain("synthetic", "token");
        verify(mailer).sendEmailChange(eq(NEW), any(), contains("token="));
    }

    @Test
    @DisplayName("재인증하지 않아 거절된 이메일 변경은 신청 기록을 남기지 않는다")
    void refusedRequest() {
        doThrow(new ApiException(ErrorCode.REAUTH_REQUIRED)).when(reauthentication).require(any());
        assertThatThrownBy(() -> emailChange().request(USER, NEW, new MockHttpServletRequest())).isInstanceOf(ApiException.class);
        verifyNoInteractions(auditJdbc);
    }

    private EmailChangeService emailChange() {
        MemberEmails memberEmails = mock(MemberEmails.class);
        when(memberEmails.findUserId(NEW)).thenReturn(null); // 아직 회원이 아닌 주소
        return new EmailChangeService(jdbc, memberEmails, new ClientIp(List.of()), reauthentication, mock(LoginMethods.class), mock(RateLimits.class),
            mailer, sessions, audit, new TransactionTemplate(mock(PlatformTransactionManager.class)), new MemberLock(jdbc), Clock.systemDefaultZone(),
            "http://localhost:3000");
    }

    /** audit_logs에 넣은 한 행의 값들 */
    private List<Object> recorded() {
        ArgumentCaptor<Object> values = ArgumentCaptor.forClass(Object.class);
        verify(auditJdbc).update(contains("INSERT INTO audit_logs"), values.capture(), values.capture(), values.capture(), values.capture(), values.capture(),
            values.capture());
        return values.getAllValues();
    }
}
