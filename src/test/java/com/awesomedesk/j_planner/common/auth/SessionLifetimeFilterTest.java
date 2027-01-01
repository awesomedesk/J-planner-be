package com.awesomedesk.j_planner.common.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.awesomedesk.j_planner.common.net.ClientIp;
import com.awesomedesk.j_planner.config.SessionConfig;
import com.awesomedesk.j_planner.support.TestClock;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;

/**
 * 로그인 기록(Redis)은 로그인부터 30일을 넘겨 남지 않는다 (#333, D-061 최대 30일).
 * 실제 Spring Session 필터 + 우리 필터 + {@link DeviceSessions}를 메모리 저장소로 돌린다 — Redis·DB 없음.
 * Redis 키의 실제 수명은 US34LoginAcceptanceTest(통합)에서 본다.
 */
class SessionLifetimeFilterTest {

    private static final long USER = 7;
    private static final Duration IDLE = Duration.ofDays(14);
    private static final Duration MAX = Duration.ofDays(30);

    private final Map<String, org.springframework.session.Session> store = new ConcurrentHashMap<>();
    private final TestClock clock = new TestClock(Instant.now(), ZoneId.of("Asia/Seoul"));
    private final CreatedSession createdSession = new CreatedSession();
    private final IndexedMapRepository repository = repository();
    private final DeviceSessions devices = new DeviceSessions(repository, new ClientIp(List.of()),
        new HttpSessionSecurityContextRepository(), clock, createdSession);

    private IndexedMapRepository repository() {
        AspectJProxyFactory factory = new AspectJProxyFactory(new IndexedMapRepository(store));
        factory.setProxyTargetClass(true);
        factory.addAspect(createdSession);
        return factory.getProxy();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("로그인 직후와 16일째까지는 미사용 만료 14일 그대로 — 쓰는 동안 로그인이 유지된다")
    void idleFourteenDaysUntilDaySixteen() throws Exception {
        String id = login("Mac");
        assertThat(interval(id)).isEqualTo(IDLE);
        for (int day = 1; day <= 16; day++) {
            clock.advance(Duration.ofDays(1));
            use(id);
            assertThat(interval(id)).as("%d일째", day).isEqualTo(IDLE);
        }
    }

    @Test
    @DisplayName("16일이 지나면 만료가 '로그인 + 30일'에 맞춰 짧아진다 — 계속 써도 기록은 30일을 넘지 않는다")
    void neverOutlivesThirtyDays() throws Exception {
        String id = login("Mac");
        Duration used = Duration.ZERO;
        for (Duration at : List.of(Duration.ofDays(17), Duration.ofDays(25), Duration.ofDays(29), MAX.minusMinutes(1), MAX.minusSeconds(1))) {
            clock.advance(at.minus(used));
            used = at;
            use(id);
            assertThat(interval(id)).as("로그인 뒤 %s", at).isEqualTo(MAX.minus(at));
        }
    }

    @Test
    @DisplayName("30일이 지난 요청에는 1초만 남긴다 — 0이나 음수(Spring Session에서 '만료 없음')가 되지 않는다")
    void afterThirtyDaysExpiresAtOnce() throws Exception {
        String id = login("Mac");
        clock.advance(MAX.plusDays(3));
        use(id);
        assertThat(interval(id)).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    @DisplayName("세션을 읽지 않은 요청은 마지막 사용 시각도 만료도 바꾸지 않는다 (14일 미사용 기준 그대로)")
    void requestWithoutSessionAccessDoesNotTouch() throws Exception {
        String id = login("Mac");
        Instant before = store.get(id).getLastAccessedTime();
        clock.advance(Duration.ofDays(20));
        Thread.sleep(5);
        exchange(id, "Mac", request -> { });
        assertThat(store.get(id).getLastAccessedTime()).isEqualTo(before);
        assertThat(interval(id)).isEqualTo(IDLE);
    }

    @Test
    @DisplayName("로그인 전 세션(구글 시작 10분)은 건드리지 않는다")
    void preLoginSessionUnchanged() throws Exception {
        String id = exchange(null, "Mac", request -> request.getSession(true).setMaxInactiveInterval(600));
        clock.advance(Duration.ofDays(29));
        use(id);
        assertThat(interval(id)).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    @DisplayName("기기 목록·이 기기 표시·다른 기기 로그아웃은 만료를 줄인 뒤에도 그대로")
    void deviceListStillWorks() throws Exception {
        String mac = login("Mac");
        clock.advance(Duration.ofDays(20));
        String phone = login("iPhone");
        List<DeviceSessions.Device> seen = new java.util.ArrayList<>();
        exchange(mac, "Mac", request -> seen.addAll(devices.list(USER, request)));

        assertThat(seen).extracting(DeviceSessions.Device::userAgent).containsExactlyInAnyOrder("Mac", "iPhone");
        assertThat(seen).filteredOn(DeviceSessions.Device::current).singleElement().extracting(DeviceSessions.Device::userAgent).isEqualTo("Mac");
        assertThat(interval(mac)).isEqualTo(Duration.ofDays(10));
        assertThat(interval(phone)).isEqualTo(IDLE); // 다른 기기의 만료는 그 기기 로그인 기준

        assertThat(devices.endOthers(USER, mac)).isEqualTo(1);
        assertThat(store).containsOnlyKeys(mac);
    }

    @Test
    @DisplayName("다시 로그인하면 새 30일 — 이전 기록은 없어지고 만료는 14일부터")
    void newLoginStartsOver() throws Exception {
        String old = login("Mac");
        clock.advance(Duration.ofDays(29));
        String fresh = exchange(old, "Mac", request -> devices.start(USER, request, new MockHttpServletResponse()));
        assertThat(store).containsOnlyKeys(fresh);
        assertThat(interval(fresh)).isEqualTo(IDLE);
    }

    @Test
    @DisplayName("설정: Spring Session 필터 바로 다음에, 14일·30일로 등록한다 (구글 연결처럼 필터에서 끝나는 요청도 포함)")
    void registeredRightAfterSessionFilter() {
        var registration = new SessionConfig().sessionLifetimeFilter(clock);
        assertThat(registration.getOrder()).isEqualTo(SessionRepositoryFilter.DEFAULT_ORDER + 1);
        assertThat(registration.getFilter()).isInstanceOf(SessionLifetimeFilter.class);
        assertThat(Duration.ofSeconds(SessionConfig.IDLE_SECONDS)).isEqualTo(IDLE);
        assertThat(SessionConfig.MAX_AGE).isEqualTo(MAX);
    }

    // ------------------------------------------------------------------ 준비

    private String login(String userAgent) throws Exception {
        return exchange(null, userAgent, request -> devices.start(USER, request, new MockHttpServletResponse()));
    }

    private void use(String id) throws Exception {
        exchange(id, "Mac", request -> request.getSession(false));
    }

    private Duration interval(String id) {
        return store.get(id).getMaxInactiveInterval();
    }

    /** 요청 하나: Spring Session 필터 → 우리 필터 → handler. @return 응답에 새 세션 쿠키가 있으면 그 ID, 없으면 보낸 ID */
    private String exchange(String sessionId, String userAgent, Consumer<HttpServletRequest> handler) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/anything");
        request.addHeader("User-Agent", userAgent);
        if (sessionId != null) {
            request.setCookies(new Cookie("SESSION", java.util.Base64.getEncoder().encodeToString(sessionId.getBytes())));
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        SessionLifetimeFilter lifetime = new SessionLifetimeFilter(clock, MAX, IDLE);
        FilterChain end = (req, res) -> handler.accept((HttpServletRequest) req);
        FilterChain ours = (req, res) -> lifetime.doFilter((HttpServletRequest) req, (HttpServletResponse) res, end);
        new SessionRepositoryFilter<>(repository).doFilter(request, response, ours);
        Cookie cookie = response.getCookie("SESSION");
        return cookie == null || cookie.getValue().isEmpty() ? sessionId : new String(java.util.Base64.getDecoder().decode(cookie.getValue()));
    }

    /** 회원별 찾기가 되는 메모리 저장소. 새 세션의 미사용 만료 = 14일 (SessionConfig와 같음) */
    private static class IndexedMapRepository implements FindByIndexNameSessionRepository<MapSession> {

        private final Map<String, org.springframework.session.Session> store;
        private final MapSessionRepository delegate;

        IndexedMapRepository(Map<String, org.springframework.session.Session> store) {
            this.store = store;
            this.delegate = new MapSessionRepository(store);
            this.delegate.setDefaultMaxInactiveInterval(IDLE);
        }

        @Override
        public Map<String, MapSession> findByIndexNameAndIndexValue(String indexName, String indexValue) {
            return store.values().stream().filter(s -> indexValue.equals(s.getAttribute(indexName)))
                .collect(Collectors.toMap(org.springframework.session.Session::getId, s -> (MapSession) s));
        }

        @Override
        public MapSession createSession() {
            return delegate.createSession();
        }

        @Override
        public void save(MapSession session) {
            delegate.save(session);
        }

        @Override
        public MapSession findById(String id) {
            return delegate.findById(id);
        }

        @Override
        public void deleteById(String id) {
            delegate.deleteById(id);
        }
    }
}
