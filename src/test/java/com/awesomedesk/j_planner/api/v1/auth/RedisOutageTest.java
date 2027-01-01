package com.awesomedesk.j_planner.api.v1.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.api.v1.auth.google.GoogleAccounts;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleOidcConfig;
import com.awesomedesk.j_planner.api.v1.auth.google.GoogleSignupService;
import com.awesomedesk.j_planner.api.v1.health.HealthController;
import com.awesomedesk.j_planner.api.v1.me.MeService;
import com.awesomedesk.j_planner.api.v1.user.DormantAccounts;
import com.awesomedesk.j_planner.common.api.RequestLimits;
import com.awesomedesk.j_planner.common.audit.AuditLogger;
import com.awesomedesk.j_planner.common.auth.AuthUser;
import com.awesomedesk.j_planner.common.auth.CreatedSession;
import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.EndedSessions;
import com.awesomedesk.j_planner.common.auth.RedisWaits;
import com.awesomedesk.j_planner.common.auth.SessionStoreErrors;
import com.awesomedesk.j_planner.common.error.GlobalExceptionHandler;
import com.awesomedesk.j_planner.common.error.ProblemWriter;
import com.awesomedesk.j_planner.common.net.ClientIp;
import com.awesomedesk.j_planner.common.ratelimit.RateLimitKeys;
import com.awesomedesk.j_planner.common.ratelimit.RateLimits;
import com.awesomedesk.j_planner.config.ClockConfig;
import com.awesomedesk.j_planner.config.SecurityConfig;
import com.awesomedesk.j_planner.config.SessionConfig;
import com.awesomedesk.j_planner.config.WebConfig;
import com.awesomedesk.j_planner.support.FakeRedis;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Redis가 꺼지거나 답하지 않을 때 요청이 얼마나 기다리는지 (#333). FE는 10초 뒤에 포기하므로 그 전에 실패를 돌려준다.
 * <p>
 * 실제 톰캣·Redis 연결 설정(운영 {@code application.yml}의 값)·세션·보안 필터·로그인 코드에 가짜 Redis({@link FakeRedis})를 붙인다.
 * DB는 가짜라 DB 시간은 들어 있지 않다.
 */
class RedisOutageTest {

    /** FE {@code utils/api/client.ts}의 요청 제한 시간 */
    private static final Duration FE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration SHORT_WAIT = Duration.ofMillis(400);
    private static final long USER = 7;

    private FakeRedis redis;
    private ConfigurableApplicationContext app;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void startRedis() throws Exception {
        redis = new FakeRedis();
    }

    @AfterEach
    void stop() throws Exception {
        if (app != null) {
            app.close();
        }
        redis.close();
    }

    private record Answer(int status, long millis, String body, String session) {
    }

    @Test
    @DisplayName("답 없는 Redis: 로그인된 요청·새 로그인은 운영 설정으로 10초 전에 500, 쿠키 없는 건강 확인은 바로 200. 다시 답하면 로그인도 그대로 200")
    void silent() throws Exception {
        start(null);
        String session = login().session();

        redis.answerOnly(0);
        assertFailsInTime("me", call("me", session));
        assertFailsInTime("login", call("login", session));
        assertFailsInTime("touch", call("touch", session));
        Answer health = call("health", null);
        System.out.println("[측정] health " + health.status() + " " + health.millis() + "ms");
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.millis()).isLessThan(1000);
        assertInTime("로그인 쿠키를 붙인 health", call("health", session)); // 세션을 읽으므로 200이 아니다
        Answer actuator = actuatorHealth();
        assertThat(actuator.status()).isEqualTo(503);
        assertInTime("actuator", actuator);

        redis.answerAll();
        assertThat(me(session).status()).isEqualTo(200);
        assertThat(login().status()).isEqualTo(200);
        assertThat(actuatorHealth().status()).isEqualTo(200);
    }

    @Test
    @DisplayName("답하다가 멈춘 Redis: 세션을 읽은 뒤 멈춰도 로그인된 요청은 운영 설정으로 10초 전에 500")
    void stallsAfterSessionRead() throws Exception {
        start(null);
        String session = login().session();

        redis.answerOnly(1);
        assertFailsInTime("me", call("me", session));
    }

    @Test
    @DisplayName("꺼진 Redis: 10초 전에 500, 쿠키 없는 건강 확인은 바로 200. 다시 켜면 서버를 다시 켜지 않아도 같은 로그인으로 200")
    void stopped() throws Exception {
        start(null);
        String session = login().session();

        redis.stop();
        assertFailsInTime("me", call("me", session));
        assertFailsInTime("login", call("login", null));
        assertThat(call("health", null).status()).isEqualTo(200);

        redis.start();
        long start = System.nanoTime();
        Answer answer = me(session);
        while (answer.status() != 200 && System.nanoTime() - start < Duration.ofSeconds(40).toNanos()) { // 다시 연결하는 간격은 30초까지 길어진다
            answer = me(session);
        }
        System.out.println("[측정] 다시 켠 뒤 첫 200까지 " + (System.nanoTime() - start) / 1_000_000 + "ms");
        assertThat(answer.status()).isEqualTo(200);
        assertThat(actuatorHealth().status()).isEqualTo(200);
    }

    /** 대기 시간을 짧게 바꿔 모든 자리를 훑는다 */
    @ParameterizedTest
    @ValueSource(strings = {"me", "touch", "login", "login-again", "logout", "withdraw", "sessions", "csrf"})
    @DisplayName("요청의 어느 Redis 명령에서 멈춰도 한 요청이 기다리는 것은 많아야 두 번 (실패 한 번 + 세션 끝내기 한 번)")
    void waitsAtMostTwice(String what) throws Exception {
        start(SHORT_WAIT.toMillis() + "ms");
        String session = login().session();
        redis.answerAll();
        assertThat(call(what, session).status()).isBetween(200, 299);
        int commands = redis.answered();

        long longest = 0;
        List<String> tooLong = new ArrayList<>();
        for (int n = 0; n < commands; n++) {
            redis.answerAll();
            Thread.sleep(50); // 밀린 명령
            redis.clear();
            session = login().session();
            redis.answerOnly(n);
            Answer answer = call(what, session);
            longest = Math.max(longest, answer.millis());
            if (answer.millis() >= SHORT_WAIT.multipliedBy(3).toMillis()) {
                tooLong.add(n + "번째 뒤: " + answer.millis() + "ms");
            }
        }
        System.out.println("[측정] " + what + " 명령 " + commands + "곳, 가장 긴 것 " + longest + "ms (대기 한 번 = " + SHORT_WAIT.toMillis() + "ms)");
        assertThat(tooLong).isEmpty();
    }

    private static void assertFailsInTime(String what, Answer answer) {
        assertThat(answer.status()).as(what).isEqualTo(500);
        assertInTime(what, answer);
    }

    private static void assertInTime(String what, Answer answer) {
        System.out.println("[측정] " + what + " " + answer.status() + " " + answer.millis() + "ms");
        assertThat(answer.millis()).as(what).isLessThan(FE_TIMEOUT.toMillis());
    }

    private Answer actuatorHealth() throws Exception {
        return send(port("local.management.port"), "GET", "/actuator/health", null);
    }

    private Answer call(String what, String session) throws Exception {
        return switch (what) {
            case "me" -> me(session);
            case "login" -> login();
            case "login-again" -> send("POST", "/api/v1/auth/login", session);
            case "logout" -> send("POST", "/api/v1/auth/logout", session);
            case "touch" -> send("POST", "/api/v1/test/touch", session);
            case "withdraw" -> send("DELETE", "/api/v1/test/member", session);
            case "sessions" -> send("GET", "/api/v1/test/sessions", session);
            case "csrf" -> send("GET", "/api/v1/auth/csrf", session);
            default -> send("GET", "/api/v1/health", session);
        };
    }

    private Answer me(String session) throws Exception {
        return send("GET", "/api/v1/test/me", session);
    }

    private Answer login() throws Exception {
        return send("POST", "/api/v1/auth/login", null);
    }

    private Answer send(String method, String path, String session) throws Exception {
        return send(port("local.server.port"), method, path, session);
    }

    private Answer send(int port, String method, String path, String session) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(FE_TIMEOUT)
            .header("Cookie", "__Host-XSRF-TOKEN=t" + (session == null ? "" : "; " + SessionConfig.COOKIE + "=" + session))
            .header("X-XSRF-TOKEN", "t").header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString("{\"email\":\"member@test.local\",\"password\":\"password\"}")).build();
        long start = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException cut) { // 시간 초과이거나, 본문을 쓰다 세션 저장이 실패해 응답이 끊김
            return new Answer(0, (System.nanoTime() - start) / 1_000_000, cut.toString(), null);
        }
        long millis = (System.nanoTime() - start) / 1_000_000;
        String cookie = response.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith(SessionConfig.COOKIE + "="))
            .map(c -> c.substring(SessionConfig.COOKIE.length() + 1, c.indexOf(';'))).findFirst().orElse(null);
        return new Answer(response.statusCode(), millis, response.body(), cookie);
    }

    private int port(String name) {
        return app.getEnvironment().getRequiredProperty(name, Integer.class);
    }

    /** @param timeout 대기 시간을 바꿔 볼 때. null이면 운영 설정 그대로 */
    private void start(String timeout) throws Exception {
        List<String> settings = new ArrayList<>(List.of("server.port=0", "management.server.port=0",
            "spring.data.redis.host=127.0.0.1", "spring.data.redis.port=" + redis.port(), "spring.data.redis.database=0",
            "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
            "app.auth.google.client-id=synthetic", "app.auth.google.client-secret=synthetic",
            "app.auth.google.authorization-uri=https://google.example.com/auth", "app.auth.google.token-uri=https://google.example.com/token",
            "app.auth.google.jwk-set-uri=https://google.example.com/certs", "app.auth.google.issuer=https://google.example.com"));
        for (PropertySource<?> document : new YamlPropertySourceLoader().load("main", new FileSystemResource("src/main/resources/application.yml"))) {
            for (String name : List.of("spring.data.redis.timeout", "spring.data.redis.connect-timeout")) {
                Object value = timeout != null ? timeout : document.getProperty(name);
                if (value != null) {
                    settings.add(name + "=" + value);
                }
            }
        }
        app = new SpringApplicationBuilder(App.class).run(settings.stream().map(s -> "--" + s).toArray(String[]::new));
    }

    @RestController
    static class TestController {

        private final DeviceSessions sessions;

        TestController(DeviceSessions sessions) {
            this.sessions = sessions;
        }

        @GetMapping("/api/v1/test/me")
        Map<String, Long> me(AuthUser user) {
            return Map.of("id", user.userId());
        }

        @PostMapping("/api/v1/test/touch")
        Map<String, Long> touch(AuthUser user, HttpServletRequest request) {
            request.getSession().setAttribute("k", System.nanoTime());
            return Map.of("id", user.userId());
        }

        @GetMapping("/api/v1/test/sessions")
        int sessions(AuthUser user, HttpServletRequest request) {
            return sessions.list(user.userId(), request).size();
        }

        /** 탈퇴와 같은 순서의 로그아웃 */
        @DeleteMapping("/api/v1/test/member")
        void withdraw(AuthUser user, HttpServletRequest request) {
            sessions.endAll(user.userId(), request);
            sessions.endAll(user.userId());
        }
    }

    @EnableAutoConfiguration
    @Import({TestController.class, AuthController.class, HealthController.class, LoginService.class, LoginRateLimiter.class, RateLimits.class, RateLimitKeys.class,
        RequestLimits.class, ClientIp.class, DeviceSessions.class, CreatedSession.class, EndedSessions.class, RedisWaits.class, SessionStoreErrors.class, SessionConfig.class,
        SecurityConfig.class, GoogleOidcConfig.class, WebConfig.class, ClockConfig.class, ProblemWriter.class, GlobalExceptionHandler.class})
    static class App {

        @Bean
        JdbcTemplate jdbc() {
            JdbcTemplate jdbc = mock(JdbcTemplate.class);
            ResultSet row = mock(ResultSet.class, call -> call.getMethod().getReturnType() == long.class ? (Object) USER : false);
            when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
            when(jdbc.queryForList(anyString(), eq(Boolean.class), any(Object[].class))).thenReturn(List.of(false)); // 1분마다 보는 정지 여부
            return jdbc;
        }

        @Bean
        PasswordCredentials credentials() {
            return mock(PasswordCredentials.class, call -> call.getMethod().getReturnType() == String.class ? "hash" : null);
        }

        @Bean
        PasswordVerifier verifier() {
            return mock(PasswordVerifier.class, call -> call.getMethod().getReturnType() == boolean.class ? true : null);
        }

        @Bean
        DormantAccounts dormantAccounts() {
            DormantAccounts dormant = mock(DormantAccounts.class);
            when(dormant.recordLogin(anyLong(), any(), any(), any())).thenAnswer(call -> {
                call.<Runnable>getArgument(3).run();
                return new DormantAccounts.LoginRecord(true, null);
            });
            return dormant;
        }

        @Bean
        MeService meService() {
            return mock(MeService.class, Mockito.RETURNS_DEEP_STUBS);
        }

        @Bean
        AuditLogger audit() {
            return mock(AuditLogger.class);
        }

        @Bean
        SignupService signup() {
            return mock(SignupService.class);
        }

        @Bean
        PasswordResetService passwordReset() {
            return mock(PasswordResetService.class);
        }

        @Bean
        GoogleAccounts googleAccounts() {
            return mock(GoogleAccounts.class);
        }

        @Bean
        GoogleSignupService googleSignup() {
            return mock(GoogleSignupService.class);
        }
    }
}
