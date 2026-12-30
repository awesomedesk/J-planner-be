package com.awesomedesk.j_planner.api.v1.auth.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.api.v1.auth.LoginMethods;
import com.awesomedesk.j_planner.api.v1.auth.PasswordCredentials;
import com.awesomedesk.j_planner.api.v1.user.DormantAccounts;
import com.awesomedesk.j_planner.api.v1.user.MemberEmails;
import com.awesomedesk.j_planner.api.v1.user.UserDataInitializer;
import com.awesomedesk.j_planner.common.audit.AuditEvent;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.Reauthentication;
import com.awesomedesk.j_planner.common.mail.AuthMailer;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

/** 구글 재인증 실패도 REAUTH_FAILED로 남고, 구글 번호·이메일은 넣지 않는다 (#499) */
class GoogleReauthAuditTest {

    private static final long USER = 7;

    private final UserIdentities identities = mock(UserIdentities.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final Reauthentication reauthentication = mock(Reauthentication.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final GoogleAccounts accounts = new GoogleAccounts(mock(JdbcTemplate.class), identities, mock(PasswordCredentials.class),
        mock(UserDataInitializer.class), reauthentication, audit, mock(AuthMailer.class), mock(TransactionTemplate.class), mock(LoginMethods.class),
        mock(MemberEmails.class), mock(DormantAccounts.class), Clock.systemDefaultZone());
    private final GoogleProfile google = new GoogleProfile("synthetic-sub", "kim.synthetic@example.com", true, "김");

    @Test
    @DisplayName("다른 구글 계정이면 REAUTH_FAILED {method: GOOGLE}")
    void otherAccount() {
        when(identities.findUserBySubject(any())).thenReturn(8L);
        assertThat(accounts.reauth(USER, google, Instant.now(), request)).isEqualTo(GoogleFlow.GOOGLE_ACCOUNT_MISMATCH);
        verify(audit).user(USER, AuditEvent.valueOf("REAUTH_FAILED"), request, Map.of("method", "GOOGLE"));
    }

    @Test
    @DisplayName("구글에서 다시 로그인하지 않았으면 REAUTH_FAILED, 제대로 했으면 기록 없음")
    void staleThenFresh() {
        when(identities.findUserBySubject(any())).thenReturn(USER);
        assertThat(accounts.reauth(USER, google, Instant.now().minusSeconds(3600), request)).isEqualTo(GoogleFlow.GOOGLE_FAILED);
        verify(audit).user(USER, AuditEvent.valueOf("REAUTH_FAILED"), request, Map.of("method", "GOOGLE"));

        assertThat(accounts.reauth(USER, google, Instant.now(), request)).isNull();
        verify(reauthentication).mark(request);
        verifyNoMoreInteractions(audit);
    }
}
