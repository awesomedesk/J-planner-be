package com.awesomedesk.j_planner.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;

import com.awesomedesk.j_planner.common.api.RequestLimits;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.AccountTicketCheck;
import com.awesomedesk.j_planner.common.auth.AccountTickets;
import com.awesomedesk.j_planner.common.auth.AuthUser;
import com.awesomedesk.j_planner.common.auth.SessionPolicyInterceptor;
import com.awesomedesk.j_planner.common.error.ApiException;
import com.awesomedesk.j_planner.common.error.ErrorCode;
import com.awesomedesk.j_planner.common.metrics.SecurityMetrics;
import com.awesomedesk.j_planner.common.ratelimit.RateLimits;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;
import org.yaml.snakeyaml.Yaml;

/**
 * 확인표를 보는 범위가 계약(08 13-9, openapi)과 같은지 (#539 검증 사례 가·나의 범위).
 * 실제 {@link WebConfig}가 붙이는 인터셉터를 openapi의 모든 API 주소로 차례로 불러 본다. 새 API가 빠지면 실패한다.
 */
class AccountTicketScopeTest {

    private static final long A = 7;
    private static final long B = 8;
    /** 예외 15개 + 시작 허용으로 대신하는 2개 */
    private static final Set<String> NOT_CHECKED = Set.of("GET /health",
        "GET /auth/csrf", "POST /auth/signup", "POST /auth/signup/resend", "POST /auth/signup/verify", "POST /auth/login", "POST /auth/logout",
        "POST /auth/password/forgot", "POST /auth/password/reset", "GET /auth/google", "GET /auth/google/signup", "POST /auth/google/signup",
        "GET /auth/google/callback", "GET /me", "POST /me/email/verify",
        "GET /me/identities/google/connect", "GET /me/reauth/google");
    /** 필수를 껐을 때에도 확인표가 있어야 하는 곳 */
    private static final Set<String> ALWAYS_REQUIRED = Set.of("GET /me/account-check", "POST /me/google/start");

    private final AccountTickets tickets = new AccountTickets("", true);
    private final RateLimits rateLimits = mock(RateLimits.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void loginAsB() {
        SecurityContextHolder.getContext().setAuthentication(new AuthUser(B).toAuthentication());
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("A 화면의 확인표로 B가 부르면: 46개 모두 409이고 B의 요청 횟수·감사 기록이 그대로, 예외와 시작 허용 17개는 통과")
    void otherMembersTicket() throws Exception {
        for (boolean required : new boolean[] {true, false}) {
            Map<String, Object> result = callAll(required, tickets.issue(A));

            assertThat(withResult(result, ErrorCode.ACCOUNT_CHANGED)).hasSize(46).doesNotContainAnyElementsOf(NOT_CHECKED);
            assertThat(withResult(result, "통과")).isEqualTo(new TreeSet<>(NOT_CHECKED));
        }
        onlyUncheckedApisCounted(2);
        assertThat(meters.counter("jp.account.ticket.rejected", "reason", "CHANGED").count()).isEqualTo(92);
    }

    @Test
    @DisplayName("필수: 확인표가 없거나 깨지면 46개 모두 428")
    void required() throws Exception {
        for (String ticket : new String[] {null, "broken"}) {
            Map<String, Object> result = callAll(true, ticket);

            assertThat(withResult(result, ErrorCode.CLIENT_UPDATE_REQUIRED)).hasSize(46);
            assertThat(withResult(result, "통과")).isEqualTo(new TreeSet<>(NOT_CHECKED));
        }
        onlyUncheckedApisCounted(2);
        assertThat(meters.counter("jp.account.ticket.rejected", "reason", "MISSING").count()).isEqualTo(46);
        assertThat(meters.counter("jp.account.ticket.rejected", "reason", "UNREADABLE").count()).isEqualTo(46);
    }

    @Test
    @DisplayName("필수를 껐을 때(문제가 생겨 되돌린 경우): 없으면 통과시키고 센다. 전용 확인·구글 시작은 428, 깨진 값은 모두 428")
    void optional() throws Exception {
        assertThat(withResult(callAll(false, null), ErrorCode.CLIENT_UPDATE_REQUIRED)).isEqualTo(new TreeSet<>(ALWAYS_REQUIRED));
        assertThat(meters.counter("jp.account.ticket.rejected", "reason", "MISSING").count()).isEqualTo(46);

        assertThat(withResult(callAll(false, "broken"), ErrorCode.CLIENT_UPDATE_REQUIRED)).hasSize(46);
    }

    @Test
    @DisplayName("같은 회원의 확인표는 모두 통과")
    void sameMember() throws Exception {
        assertThat(withResult(callAll(true, tickets.issue(B)), "통과")).hasSize(63);
    }

    @Test
    @DisplayName("필수 설정이 켜졌는지 지표로: 켜짐 1, 꺼짐 0 — 서버를 켜면 바로 (08 13-8)")
    void requiredGauge() {
        for (boolean required : new boolean[] {true, false}) {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            new AccountTicketCheck(tickets, new SecurityMetrics(registry), required);
            assertThat(registry.get("jp.account.ticket.required").gauge().value()).isEqualTo(required ? 1 : 0);
        }
    }

    @Test
    @DisplayName("실제 설정 파일: 로컬·tst·prd 모두 아무것도 적지 않으면 필수, 문제가 생기면 false로 낮출 수 있다. tst·prd는 키가 없으면 켜지지 않는다")
    void profileDefaults() throws Exception {
        for (String name : new String[] {"local", "tst", "prd"}) {
            assertThat(profile(name, Map.of()).getProperty("app.account-ticket.required")).as(name).isEqualTo("true");
            assertThat(profile(name, Map.of("JP_ACCOUNT_TICKET_REQUIRED", "false")).getProperty("app.account-ticket.required")).as(name).isEqualTo("false");
        }
        for (String name : new String[] {"prd", "tst"}) {
            assertThatThrownBy(() -> profile(name, Map.of()).resolveRequiredPlaceholders("${app.account-ticket.key}"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("JP_ACCOUNT_TICKET_KEY");
        }
    }

    /** 앱과 같은 순서: 환경 변수 → 프로필 파일 → application.yml(이 시험에서는 main의 파일) */
    private static StandardEnvironment profile(String name, Map<String, Object> env) throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        sources.forEach(source -> sources.remove(source.getName()));
        sources.addLast(new MapPropertySource("env", env));
        YamlPropertySourceLoader yaml = new YamlPropertySourceLoader();
        yaml.load(name, new ClassPathResource("profile/application-" + name + ".yml")).forEach(sources::addLast);
        yaml.load("common", new FileSystemResource("src/main/resources/application.yml")).forEach(sources::addLast);
        return environment;
    }

    /** 요청 횟수를 쓴 것은 확인하지 않는 로그인 API 4개(GET /me, 이메일 확인 링크, 구글 이동 2개)뿐 — 막힌 46개는 0번 */
    private void onlyUncheckedApisCounted(int rounds) {
        assertThat(mockingDetails(rateLimits).getInvocations()).hasSize(4 * rounds);
        verifyNoInteractions(audit);
    }

    private static Set<String> withResult(Map<String, Object> results, Object wanted) {
        Set<String> found = new TreeSet<>();
        results.forEach((api, result) -> {
            if (result.equals(wanted)) {
                found.add(api);
            }
        });
        return found;
    }

    /** openapi의 API마다 → 통과 또는 오류 코드 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> callAll(boolean required, String ticket) throws Exception {
        List<MappedInterceptor> interceptors = interceptors(required);
        Map<String, Object> results = new TreeMap<>();
        try (InputStream spec = getClass().getResourceAsStream("/static/openapi.yaml")) {
            Map<String, Map<String, Object>> paths = (Map<String, Map<String, Object>>) new Yaml().<Map<String, Object>>load(spec).get("paths");
            for (String path : paths.keySet()) {
                for (String method : paths.get(path).keySet()) {
                    if (!method.equals("parameters")) {
                        results.put(method.toUpperCase() + " " + path, call(interceptors, method.toUpperCase(), path.replaceAll("\\{\\w+}", "1"), ticket));
                    }
                }
            }
        }
        assertThat(results).hasSize(63);
        return results;
    }

    private static Object call(List<MappedInterceptor> interceptors, String method, String path, String ticket) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/v1" + path);
        if (ticket != null) {
            request.addHeader("X-JP-Account-Ticket", ticket);
        }
        ServletRequestPathUtils.parseAndCache(request);
        Throwable refused = catchThrowable(() -> {
            for (MappedInterceptor interceptor : interceptors) {
                if (interceptor.matches(request)) {
                    interceptor.preHandle(request, new MockHttpServletResponse(), new Object());
                }
            }
        });
        if (refused == null) {
            return "통과";
        }
        assertThat(refused).isInstanceOf(ApiException.class);
        return ((ApiException) refused).getErrorCode();
    }

    private List<MappedInterceptor> interceptors(boolean required) {
        SessionPolicyInterceptor policy = mock(SessionPolicyInterceptor.class);
        doReturn(true).when(policy).preHandle(any(), any(), any());
        AccountTicketCheck check = new AccountTicketCheck(tickets, new SecurityMetrics(meters), required);
        class Registry extends InterceptorRegistry {
            List<MappedInterceptor> all() {
                return getInterceptors().stream().map(MappedInterceptor.class::cast).toList();
            }
        }
        Registry registry = new Registry();
        new WebConfig(provider(policy), provider(check), provider(new RequestLimits(rateLimits, audit))).addInterceptors(registry);
        return registry.all();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        doAnswer(call -> {
            call.<java.util.function.Consumer<T>>getArgument(0).accept(value);
            return null;
        }).when(provider).ifAvailable(any());
        return provider;
    }
}
