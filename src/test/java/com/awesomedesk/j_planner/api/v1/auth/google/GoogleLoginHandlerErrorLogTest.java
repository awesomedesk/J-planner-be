package com.awesomedesk.j_planner.api.v1.auth.google;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.support.CapturedLogs;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;

/** 구글 콜백 처리 중 예외: 로그에 구글 번호·이메일·이름이 없고, 브라우저는 예전처럼 실패 화면으로 간다 (US-44, #333). DB 없음 */
class GoogleLoginHandlerErrorLogTest {

    private static final String SUB = "synthetic-google-sub";
    private static final String EMAIL = "kim.synthetic@example.com";
    private static final String NAME = "김합성";

    @Test
    @DisplayName("DB 중복 오류가 올라와도 종류·오류 번호·키 이름·발생 위치만 남기고 /login?error=GOOGLE_FAILED로 보낸다")
    void failureIsLoggedWithoutValues() throws Exception {
        GoogleAccounts accounts = mock(GoogleAccounts.class);
        DeviceSessions sessions = mock(DeviceSessions.class);
        String message = "Duplicate entry '" + EMAIL + "' for key 'users.uk_users_email'";
        when(accounts.login(any(), any())).thenThrow(new DuplicateKeyException(message + SUB + NAME,
            new SQLIntegrityConstraintViolationException(message, "23000", 1062)));
        GoogleLoginHandler handler = new GoogleLoginHandler(accounts, sessions, new GoogleFlow.Redirects("https://jp.example.com"),
            mock(GoogleSignupService.class));
        MockHttpServletRequest request = startedLogin();
        MockHttpServletResponse response = new MockHttpServletResponse();

        try (CapturedLogs logs = new CapturedLogs()) {
            handler.onAuthenticationSuccess(request, response, new TestingAuthenticationToken(user(), null));

            assertThat(logs.all()).doesNotContain(EMAIL, SUB, NAME, "Duplicate entry");
            assertThat(logs.of(GoogleLoginHandler.class, Level.ERROR))
                .contains("구글 콜백 처리 실패", "DuplicateKeyException", "23000", "1062", "users.uk_users_email", "GoogleLoginHandler.java:");
        }
        assertThat(response.getRedirectedUrl()).isEqualTo("https://jp.example.com/login?error=GOOGLE_FAILED");
        verifyNoInteractions(sessions);
    }

    private static MockHttpServletRequest startedLogin() {
        GoogleAuthorizationRequestStore store = new GoogleAuthorizationRequestStore();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setParameter("state", "synthetic-state");
        store.saveAuthorizationRequest(OAuth2AuthorizationRequest.authorizationCode().authorizationUri("https://accounts.example.com/auth")
            .clientId("client").redirectUri("https://jp.example.com/cb").state("synthetic-state")
            .attributes(a -> a.put(GoogleFlow.PURPOSE, "LOGIN")).build(), request, new MockHttpServletResponse());
        store.removeAuthorizationRequest(request, new MockHttpServletResponse());
        return request;
    }

    private static DefaultOidcUser user() {
        Instant now = Instant.parse("2026-09-25T00:00:00Z");
        return new DefaultOidcUser(List.of(), new OidcIdToken("synthetic-id-token", now, now.plusSeconds(60),
            Map.of("sub", SUB, "email", EMAIL, "email_verified", true, "name", NAME)));
    }
}
