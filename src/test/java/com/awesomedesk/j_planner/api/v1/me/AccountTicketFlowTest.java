package com.awesomedesk.j_planner.api.v1.me;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.awesomedesk.j_planner.api.v1.auth.EmailChangeService;
import com.awesomedesk.j_planner.api.v1.auth.PasswordChangeService;
import com.awesomedesk.j_planner.api.v1.auth.ReauthService;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleAccounts;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleOidcConfig;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleSignupService;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.AccountTicketCheck;
import com.awesomedesk.j_planner.common.auth.AccountTickets;
import com.awesomedesk.j_planner.common.auth.AuthUser;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.SessionPolicyInterceptor;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import com.awesomedesk.j_planner.common.error.ProblemWriter;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import com.awesomedesk.j_planner.config.SecurityConfig;
import com.awesomedesk.j_planner.support.CapturedLogs;
import com.awesomedesk.j_planner.support.FixedClockConfig;
import com.awesomedesk.j_planner.support.TestClock;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 다른 탭에서 계정이 바뀐 화면 막기 (08 13-9, #539) — 실제 보안 설정·세션 필터·인터셉터·구글 시작 필터로 요청을 보낸다.
 * 회원 서비스와 DB는 가짜, 세션 저장소는 메모리. 확인표 필수(첫 출시) 설정.
 */
@WebMvcTest(controllers = MeController.class,
    properties = {"app.auth.google.client-id=synthetic", "app.auth.google.client-secret=synthetic",
        "app.auth.google.authorization-uri=https://google.example.com/auth", "app.auth.google.token-uri=https://google.example.com/token",
        "app.auth.google.jwk-set-uri=https://google.example.com/certs", "app.auth.google.issuer=https://google.example.com",
        "app.web.base-url=https://jp.example.com", "app.account-ticket.required=true"})
@Import({AccountTicketFlowTest.Parts.class, SecurityConfig.class, GoogleOidcConfig.class, ProblemWriter.class, AccountTickets.class, AccountTicketCheck.class})
class AccountTicketFlowTest {

    private static final long A = 7;
    private static final long B = 8;
    private static final String CONNECT = "/api/v1/me/identities/google/connect";
    private static final String REAUTH = "/api/v1/me/reauth/google";
    private static final String NO_GOOGLE = "https://jp.example.com/me?error=GOOGLE_FAILED";

    @Autowired
    MockMvc mvc;
    @Autowired
    MapSessionRepository sessions;
    @Autowired
    TestClock clock;
    @Autowired
    JdbcTemplate jdbc;
    @MockitoBean
    MeService meService;
    @MockitoBean
    DeviceSessions deviceSessions;
    @MockitoBean
    AuditLogger audit;
    @MockitoBean
    ReauthService reauthService;
    @MockitoBean
    GoogleAccounts googleAccounts;
    @MockitoBean
    GoogleSignupService signups;
    @MockitoBean
    EmailChangeService emailChangeService;
    @MockitoBean
    PasswordChangeService passwordChangeService;
    @MockitoBean
    AccountDeletionService accountDeletionService;

    @TestConfiguration
    static class Parts {

        @Bean
        TestClock clock() {
            return new TestClock(FixedClockConfig.NOW.toInstant(), FixedClockConfig.ZONE);
        }

        @Bean
        MapSessionRepository sessions() {
            return new MapSessionRepository(new ConcurrentHashMap<>());
        }

        @Bean
        FilterRegistrationBean<Filter> sessionFilter(MapSessionRepository sessions) {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(new SessionRepositoryFilter<>(sessions));
            registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER);
            return registration;
        }

        @Bean
        JdbcTemplate jdbc() {
            return mock(JdbcTemplate.class);
        }

        @Bean
        SessionPolicyInterceptor policy(JdbcTemplate jdbc, DeviceSessions devices, Clock clock) {
            return new SessionPolicyInterceptor(jdbc, devices, clock);
        }

        @Bean
        SecurityMetrics metrics() {
            return new SecurityMetrics(new SimpleMeterRegistry());
        }
    }

    @BeforeEach
    void members() {
        when(meService.get(anyLong())).thenAnswer(call -> new MeResponse("m" + call.getArgument(0) + "@example.com", "회원", true, List.of(LoginMethod.EMAIL)));
        when(meService.updateName(anyLong(), anyString())).thenAnswer(call -> meService.get(call.getArgument(0)));
        suspended(false);
    }

    private void suspended(boolean suspended) {
        when(jdbc.queryForList(anyString(), eq(Boolean.class), any(Object[].class))).thenReturn(List.of(suspended));
    }

    /** 새로 로그인 → 세션 ID */
    private String login(long userId) {
        MapSession session = sessions.createSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT", new SecurityContextImpl(new AuthUser(userId).toAuthentication()));
        session.setAttribute("jp.loginAt", clock.millis());
        sessions.save(session);
        return session.getId();
    }

    private MockHttpServletResponse send(String method, String path, String session, String ticket, String body) throws Exception {
        MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(method), path)
            .cookie(new Cookie(SecurityConfig.CSRF_COOKIE, "t")).header("X-XSRF-TOKEN", "t").contentType(MediaType.APPLICATION_JSON);
        if (session != null) {
            request.cookie(new Cookie("SESSION", Base64.getEncoder().encodeToString(session.getBytes(StandardCharsets.UTF_8))));
        }
        if (ticket != null) {
            request.header("X-JP-Account-Ticket", ticket);
        }
        if (body != null) {
            request.content(body);
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    private String ticket(String session) throws Exception {
        MockHttpServletResponse me = send("GET", "/api/v1/me", session, null, null);
        assertThat(me.getStatus()).isEqualTo(200);
        assertThat(me.getHeader("Cache-Control")).contains("no-store");
        return JsonPath.read(me.getContentAsString(), "$.accountTicket");
    }

    private static void assertRefused(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getContentAsString()).contains("\"code\":\"" + code + "\"").doesNotContain("@example.com", "accountTicket");
    }

    @Test
    @DisplayName("A 화면을 열어 둔 채 B로 바뀌면: 조회·저장·재인증·탈퇴가 모두 409, 아무것도 하지 않는다. 입력이 틀려도 409")
    void accountChanged() throws Exception {
        String ticket = ticket(login(A));
        String sessionB = login(B);

        for (String[] call : new String[][] {{"GET", "/identities", null}, {"GET", "/sessions", null}, {"PATCH", "", "{\"name\":\"이름\"}"}, {"PATCH", "", "{깨진"},
            {"POST", "/reauth", "{\"password\":\"x\"}"}, {"PUT", "/password", "{}"}, {"DELETE", "", null}, {"GET", "/account-check", null},
            {"POST", "/google/start", "{\"purpose\":\"CONNECT\"}"}}) {
            assertRefused(send(call[0], "/api/v1/me" + call[1], sessionB, ticket, call[2]), 409, "ACCOUNT_CHANGED");
        }
        verifyNoInteractions(reauthService, passwordChangeService, accountDeletionService, googleAccounts, audit);
        verify(meService, never()).updateName(anyLong(), any());
    }

    @Test
    @DisplayName("같은 회원이 다시 로그인하면(다른 세션) 처음 확인표로 이어서 저장되고 전용 확인은 204")
    void sameMemberAgain() throws Exception {
        String ticket = ticket(login(A));
        String again = login(A);

        assertThat(send("GET", "/api/v1/me/account-check", again, ticket, null).getStatus()).isEqualTo(204);
        MockHttpServletResponse saved = send("PATCH", "/api/v1/me", again, ticket, "{\"name\":\"이름\"}");
        assertThat(saved.getStatus()).isEqualTo(200);
        assertThat(saved.getContentAsString()).doesNotContain("accountTicket");
        verify(meService).updateName(A, "이름");
    }

    @Test
    @DisplayName("확인표가 없거나 깨지면 428, GET /me와 로그인 전 요청은 확인표와 상관없이 그대로")
    void missing() throws Exception {
        String sessionB = login(B);

        assertRefused(send("PATCH", "/api/v1/me", sessionB, null, "{\"name\":\"이름\"}"), 428, "CLIENT_UPDATE_REQUIRED");
        assertRefused(send("PATCH", "/api/v1/me", sessionB, "broken", "{\"name\":\"이름\"}"), 428, "CLIENT_UPDATE_REQUIRED");
        assertRefused(send("GET", "/api/v1/me/account-check", sessionB, null, null), 428, "CLIENT_UPDATE_REQUIRED");
        assertThat(send("GET", "/api/v1/me", sessionB, ticket(login(A)), null).getContentAsString()).contains("m8@example.com");
        assertThat(send("POST", "/api/v1/me/email/verify", null, null, "{\"token\":\"x\"}").getStatus()).isEqualTo(204);
    }

    @Test
    @DisplayName("CSRF(403)·로그인 만료와 정지(401)가 확인표보다 먼저")
    void order() throws Exception {
        String ticket = ticket(login(A));
        String sessionB = login(B);

        assertRefused(send("PATCH", "/api/v1/me", null, ticket, "{}"), 401, "UNAUTHENTICATED");
        assertThat(mvc.perform(request(HttpMethod.PATCH, "/api/v1/me").header("X-JP-Account-Ticket", ticket)
            .cookie(new Cookie("SESSION", Base64.getEncoder().encodeToString(sessionB.getBytes(StandardCharsets.UTF_8))))).andReturn().getResponse().getContentAsString())
            .contains("CSRF_INVALID");
        suspended(true);
        assertRefused(send("GET", "/api/v1/me/account-check", sessionB, ticket, null), 401, "UNAUTHENTICATED");
    }

    @Test
    @DisplayName("구글 연결·재인증: 시작 확인 뒤 1분 안에 그 용도로 한 번만 구글로 간다")
    void googleStart() throws Exception {
        String session = login(A);
        String ticket = ticket(session);

        assertThat(goesTo(CONNECT, session)).isEqualTo(NO_GOOGLE); // 확인 없이
        for (String[] start : new String[][] {{"CONNECT", CONNECT}, {"REAUTH", REAUTH}}) {
            allow(start[0], session, ticket);
            clock.advance(Duration.ofSeconds(60));
            assertThat(goesTo(start[1], session)).startsWith("https://google.example.com/auth?");
            assertThat(goesTo(start[1], session)).isEqualTo(NO_GOOGLE); // 두 번째
        }
        allow("CONNECT", session, ticket);
        clock.advance(Duration.ofSeconds(61));
        assertThat(goesTo(CONNECT, session)).isEqualTo(NO_GOOGLE); // 늦음
        allow("CONNECT", session, ticket);
        assertThat(goesTo(REAUTH, session)).isEqualTo(NO_GOOGLE); // 다른 용도
        assertThat(goesTo(CONNECT, session)).isEqualTo(NO_GOOGLE); // 잘못 쓴 허용은 사라짐
    }

    @Test
    @DisplayName("구글 시작 확인 뒤 B로 바뀌면 B의 세션에는 허용이 없다. 시작할 수 없는 회원은 허용이 있어도 기존 오류 그대로")
    void googleStartAfterSwitch() throws Exception {
        String session = login(A);
        allow("CONNECT", session, ticket(session));

        assertThat(goesTo(CONNECT, login(B))).isEqualTo(NO_GOOGLE);

        doThrow(new ApiException(ErrorCode.REAUTH_REQUIRED)).when(googleAccounts).checkConnect(anyLong(), any());
        assertRefused(send("GET", CONNECT, session, null, null), 403, "REAUTH_REQUIRED");
    }

    @Test
    @DisplayName("구글 시작 확인의 용도는 CONNECT·REAUTH만")
    void googleStartPurpose() throws Exception {
        String session = login(A);
        String ticket = ticket(session);

        for (String body : new String[] {"{}", "{\"purpose\":null}", "{\"purpose\":\"LOGIN\"}", "{\"purpose\":\"connect\"}"}) {
            assertRefused(send("POST", "/api/v1/me/google/start", session, ticket, body), 400, "VALIDATION_FAILED");
        }
    }

    @Test
    @DisplayName("확인표는 로그(TRACE까지)에 남지 않는다 — 발급·통과·거절")
    void notLogged() throws Exception {
        try (CapturedLogs logs = new CapturedLogs()) {
            String session = login(A);
            String ticket = ticket(session);
            send("PATCH", "/api/v1/me", session, ticket, "{\"name\":\"이름\"}");
            send("PATCH", "/api/v1/me", login(B), ticket, "{\"name\":\"이름\"}");

            assertThat(logs.all()).isNotEmpty();
            assertThat(logs.whoLogged(ticket)).isEmpty();
        }
    }

    private void allow(String purpose, String session, String ticket) throws Exception {
        assertThat(send("POST", "/api/v1/me/google/start", session, ticket, "{\"purpose\":\"" + purpose + "\"}").getStatus()).isEqualTo(204);
    }

    private String goesTo(String path, String session) throws Exception {
        MockHttpServletResponse response = send("GET", path, session, null, null);
        assertThat(response.getStatus()).isEqualTo(302);
        return response.getHeader("Location");
    }
}
