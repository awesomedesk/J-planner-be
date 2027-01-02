package com.awesomedesk.j_planner.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleAccounts;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleOidcConfig;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleSignupService;
import com.awesomedesk.j_planner.common.auth.AuthUser;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.SessionLifetimeFilter;
import com.awesomedesk.j_planner.common.auth.SessionStoreErrors;
import com.awesomedesk.j_planner.common.error.GlobalExceptionHandler;
import com.awesomedesk.j_planner.common.error.ProblemWriter;
import com.awesomedesk.j_planner.support.CapturedLogs;
import jakarta.servlet.Filter;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;

/**
 * 컨트롤러에 닿기 전(필터)에서 난 예외가 <b>앱 안에서</b> 어디까지 가고 무엇을 남기는지 (US-44, #333 PO 댓글 8222909513).
 * 실제 설정({@link SecurityConfig}·구글 필터·{@link SessionLifetimeFilter})과 Spring Session 필터를 쓰고, 세션 저장소는 던지기만 하는 가짜다.
 * <p>
 * 이 시험은 서블릿 서버(톰캣)를 띄우지 않는다: 여기서 "밖으로 나간다"는 것은 앱이 예외를 서버에 넘긴다는 뜻까지다.
 * 서버가 그 뒤 무엇을 출력하는지는 확인하지 않는다 (미검수).
 */
@WebMvcTest(controllers = FilterErrorBoundaryTest.TestController.class,
    properties = {"app.auth.google.client-id=synthetic", "app.auth.google.client-secret=synthetic",
        "app.auth.google.authorization-uri=https://google.example.com/auth", "app.auth.google.token-uri=https://google.example.com/token",
        "app.auth.google.jwk-set-uri=https://google.example.com/certs", "app.auth.google.issuer=https://google.example.com",
        "app.web.base-url=https://jp.example.com"})
@Import({FilterErrorBoundaryTest.TestController.class, FilterErrorBoundaryTest.Filters.class, SecurityConfig.class, GoogleOidcConfig.class, ProblemWriter.class,
    SessionStoreErrors.class})
class FilterErrorBoundaryTest {

    private static final String VALUE = "kim.synthetic@example.com";

    @Autowired
    MockMvc mvc;
    @Autowired
    ThrowingSessions sessions;
    @MockitoBean
    GoogleAccounts accounts;
    @MockitoBean
    GoogleSignupService signups;
    @MockitoBean
    DeviceSessions deviceSessions;

    private CapturedLogs logs;

    @RestController
    static class TestController {

        @GetMapping("/test/session")
        String session(jakarta.servlet.http.HttpServletRequest request) {
            request.getSession(true).setAttribute("k", "v");
            return "ok";
        }

        @GetMapping("/test/session-empty")
        void sessionWithoutBody(jakarta.servlet.http.HttpServletRequest request) {
            request.getSession(true).setAttribute("k", "v");
        }

        @GetMapping("/test/fail")
        void fail() {
            throw new IllegalStateException(VALUE);
        }
    }

    /** 세션 저장소(운영은 Redis)가 실패하는 경우 */
    static class ThrowingSessions extends MapSessionRepository {

        private boolean onRead;
        private boolean onSave;

        /** 프록시를 거쳐 부르므로 필드가 아니라 메서드로 정한다 */
        public void fail(boolean read, boolean save) {
            onRead = read;
            onSave = save;
        }

        private static IllegalStateException storeError(String what) {
            return new IllegalStateException(what + VALUE, new SQLException(VALUE, "HY000", 1205)); // 겹친 원인에도 값
        }

        ThrowingSessions() {
            super(new ConcurrentHashMap<>());
        }

        @Override
        public MapSession findById(String id) {
            if (onRead) {
                throw storeError("읽기 실패 ");
            }
            return super.findById(id);
        }

        @Override
        public void save(MapSession session) {
            if (onSave) {
                throw storeError("저장 실패 ");
            }
            super.save(session);
        }
    }

    @TestConfiguration
    @EnableAspectJAutoProxy(proxyTargetClass = true) // Spring Boot 기본값과 같게
    static class Filters {

        @Bean
        java.time.Clock clock() {
            return java.time.Clock.systemUTC();
        }

        @Bean
        ThrowingSessions throwingSessions() {
            return new ThrowingSessions();
        }

        @Bean
        FilterRegistrationBean<Filter> sessionFilter(ThrowingSessions sessions) {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(new SessionRepositoryFilter<>(sessions));
            registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER);
            return registration;
        }

        @Bean
        FilterRegistrationBean<SessionLifetimeFilter> lifetimeFilter() {
            FilterRegistrationBean<SessionLifetimeFilter> registration =
                new FilterRegistrationBean<>(new SessionLifetimeFilter(Clock.systemUTC(), Duration.ofDays(30), Duration.ofDays(14)));
            registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER + 1);
            return registration;
        }
    }

    @BeforeEach
    void watchLogs() {
        sessions.fail(false, false);
        logs = new CapturedLogs();
    }

    @AfterEach
    void stop() {
        logs.close();
    }

    @Test
    @DisplayName("비교: 컨트롤러에서 난 예외는 앱이 500으로 끝내고 밖으로 넘기지 않는다. 로그에 값 없음")
    void controllerErrorStaysInside() throws Exception {
        mvc.perform(get("/test/fail")).andExpect(status().isInternalServerError());

        assertThat(logs.of(GlobalExceptionHandler.class, Level.ERROR)).contains("Unhandled exception", "IllegalStateException");
        assertThat(logs.whoLogged(VALUE)).isEmpty();
    }

    @Test
    @DisplayName("세션 읽기 실패: 앱 처리기를 거치지 않고 예외가 서버로 넘어간다(성공으로 바꾸지 않음). 넘어가는 예외와 앱 로그(TRACE까지)에 원문이 없다")
    void sessionReadError() {
        sessions.fail(true, false);

        Throwable out = catchThrowable(() -> mvc.perform(get("/api/v1/anything").cookie(new Cookie("SESSION", "c3ludGhldGlj"))));

        assertHandedOver(out, "ThrowingSessions.findById(");
    }

    @Test
    @DisplayName("본문 없는 응답 뒤 세션 저장 실패: 역시 예외가 서버로 넘어가고, 넘어가는 예외와 앱 로그에 원문이 없다")
    void sessionSaveErrorAfterEmptyResponse() {
        sessions.fail(false, true);

        Throwable out = catchThrowable(() -> mvc.perform(get("/test/session-empty")));

        assertHandedOver(out, "ThrowingSessions.save(");
    }

    @Test
    @DisplayName("본문을 쓰다 세션 저장이 거듭 실패: 예외는 서버로 넘어가고, 스프링 MVC의 WARN에는 원문 없이 종류·코드·발생 위치만")
    void sessionSaveErrorWhileWritingBody() {
        sessions.fail(false, true);

        Throwable out = catchThrowable(() -> mvc.perform(get("/test/session")));

        assertSafe(out, "ThrowingSessions.save(");
        assertThat(logs.whoLogged(VALUE)).isEmpty();
        assertThat(logs.of(GlobalExceptionHandler.class, Level.ERROR)).contains("Unhandled exception", "ThrowingSessions.save(");
        assertThat(logs.of(ExceptionHandlerExceptionResolver.class, Level.WARN)) // 스프링의 기록은 그대로 켜 둔다
            .contains("Failure in @ExceptionHandler", "IllegalStateException", "HY000", "1205", "ThrowingSessions.save(");
    }

    @Test
    @DisplayName("구글 로그인 시작 중 세션 저장 실패: 구글로 보내지 않고, 응답·로그·넘어가는 예외에 원문이 없다")
    void googleStartWithSessionError() {
        sessions.fail(false, true);

        Throwable out = catchThrowable(() -> mvc.perform(get("/api/v1/auth/google")));

        assertSafe(out, "ThrowingSessions.save(");
        assertThat(logs.whoLogged(VALUE)).isEmpty();
        assertThat(logs.of(OAuth2AuthorizationRequestRedirectFilter.class, Level.ERROR)).contains("Authorization Request failed", "ThrowingSessions.save(");
    }

    @Test
    @DisplayName("구글 연결 시작 확인 중 예상 못 한 예외: 구글로 보내지 않고 500, 로그에는 원문 없이 종류·오류 번호·발생 위치만")
    void googleConnectStartError() throws Exception {
        doThrow(dbError()).when(accounts).checkConnect(anyLong(), any());

        assertGoogleStartFailsSafely("/api/v1/me/identities/google/connect");
    }

    @Test
    @DisplayName("구글 재인증 시작 확인 중 예상 못 한 예외: 구글로 보내지 않고 500, 로그에는 원문 없이 종류·오류 번호·발생 위치만")
    void googleReauthStartError() throws Exception {
        doThrow(dbError()).when(accounts).checkReauth(anyLong());

        assertGoogleStartFailsSafely("/api/v1/me/reauth/google");
    }

    private static RuntimeException dbError() {
        return new UncategorizedSQLException("조회", "SELECT … '" + VALUE + "'", new SQLException("확인 실패 " + VALUE, "HY000", 1205));
    }

    private void assertGoogleStartFailsSafely(String path) throws Exception {
        MockHttpServletResponse response = mvc.perform(get(path).with(authentication(new AuthUser(1L).toAuthentication())))
            .andExpect(status().isInternalServerError()).andReturn().getResponse();

        assertThat(response.getRedirectedUrl()).isNull();
        assertThat(response.getContentAsString() + response.getErrorMessage()).doesNotContain(VALUE);
        assertThat(logs.whoLogged(VALUE)).isEmpty();
        assertThat(logs.of(OAuth2AuthorizationRequestRedirectFilter.class, Level.ERROR)) // 스프링 시큐리티의 기록은 그대로 켜 둔다
            .contains("Authorization Request failed", "UncategorizedSQLException", "java.sql.SQLException", "HY000", "1205",
                "GoogleAuthorizationRequests.java:", "FilterErrorBoundaryTest.dbError(");
    }

    @Test
    @DisplayName("서버가 오류 주소(/error)로 다시 부르면: 앱의 답과 로그에 예외 문구가 없다")
    void errorPage() throws Exception {
        IllegalStateException error = new IllegalStateException(VALUE);

        String body = mvc.perform(get("/error")
                .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 500)
                .requestAttr(RequestDispatcher.ERROR_EXCEPTION, new ServletException(VALUE, error))
                .requestAttr(RequestDispatcher.ERROR_MESSAGE, VALUE)
                .requestAttr(RequestDispatcher.ERROR_REQUEST_URI, "/api/v1/anything"))
            .andExpect(status().isInternalServerError()).andReturn().getResponse().getContentAsString();

        assertThat(body).contains("\"status\":500").doesNotContain(VALUE);
        assertThat(logs.whoLogged(VALUE)).isEmpty();
    }

    private void assertHandedOver(Throwable out, String where) {
        assertSafe(out, where);
        assertThat(logs.whoLogged(VALUE)).isEmpty();
        assertThat(logs.of(GlobalExceptionHandler.class, Level.ERROR)).isEmpty();
    }

    /** 실패는 그대로 전달되고(삼키지 않음), 원인 사슬·suppressed까지 값이 없고, 원인 찾기 정보는 있다 */
    private static void assertSafe(Throwable out, String where) {
        assertThat(out).isNotNull();
        StringWriter text = new StringWriter();
        out.printStackTrace(new PrintWriter(text));
        assertThat(text.toString()).doesNotContain(VALUE).contains("IllegalStateException", "SQLState HY000", "1205", where);
    }
}
