package com.awesomedesk.j_planner.config;

import com.awesomedesk.j_planner.common.auth.DeviceSessions;
import com.awesomedesk.j_planner.common.auth.EndedSessions;
import com.awesomedesk.j_planner.common.auth.RedisWaits;
import com.awesomedesk.j_planner.common.auth.SessionLifetimeFilter;
import com.awesomedesk.j_planner.common.auth.SessionPolicyInterceptor;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.data.redis.RedisIndexedSessionRepository;
import org.springframework.session.data.redis.RedisSessionMapper;
import org.springframework.session.data.redis.config.ConfigureRedisAction;
import org.springframework.session.data.redis.config.annotation.web.http.EnableRedisIndexedHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.session.web.http.SessionRepositoryFilter;

/**
 * 로그인 유지 = 서버 세션 (Spring Session + Redis, 08-api-design.md 13-1, D-061).
 * <ul>
 *   <li>키: {@code jp:session:*} (회원별 세션 찾기 인덱스 포함 — 모든 기기 로그아웃·어드민 세션 삭제, 07 11-6)</li>
 *   <li>14일 안 쓰면 만료, 로그인부터 최대 30일(연장 없음, {@code SessionPolicyInterceptor}), 기기 10대({@code DeviceSessions}).
 *       Redis 기록도 로그인부터 30일까지만 ({@code SessionLifetimeFilter}, #333)</li>
 *   <li>쿠키 {@code __Host-JP_SID}: Secure · HttpOnly · SameSite=Lax · Path=/ · Domain 없음 · 30일 (브라우저를 껐다 켜도 유지)</li>
 *   <li>끝낸 세션은 늦게 끝난 요청이 되살리지 못한다 ({@code EndedSessions}, #333)</li>
 *   <li>Redis가 답하지 않으면 한 요청에서 한 번만 기다리고 실패한다 ({@code RedisWaits}, 대기 시간은 application.yml, #333)</li>
 *   <li>Redis CONFIG 명령은 쓰지 않는다(운영 Redis는 막음). 만료 알림이 필요하면 redis.conf에 {@code notify-keyspace-events Egx}</li>
 * </ul>
 */
@Configuration
@EnableRedisIndexedHttpSession(maxInactiveIntervalInSeconds = SessionConfig.IDLE_SECONDS, redisNamespace = SessionConfig.NAMESPACE)
public class SessionConfig {

    public static final String NAMESPACE = "jp:session";
    public static final String COOKIE = "__Host-JP_SID";
    public static final int IDLE_SECONDS = 14 * 24 * 60 * 60;
    public static final Duration MAX_AGE = Duration.ofDays(30);

    @Bean
    public CookieSerializer cookieSerializer() {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookieName(COOKIE);
        serializer.setCookiePath("/");
        serializer.setUseSecureCookie(true);
        serializer.setUseHttpOnlyCookie(true);
        serializer.setSameSite("Lax");
        serializer.setCookieMaxAge((int) MAX_AGE.toSeconds());
        return serializer;
    }

    @Bean
    public SessionPolicyInterceptor sessionPolicyInterceptor(JdbcTemplate jdbc, DeviceSessions deviceSessions, Clock clock) {
        return new SessionPolicyInterceptor(jdbc, deviceSessions, clock);
    }

    /** Spring Session 필터 바로 앞 — 그 필터가 요청 끝에 저장하는 것까지 한 요청으로 센다 ({@link RedisWaits}) */
    @Bean
    public FilterRegistrationBean<Filter> redisWaitsFilter() {
        FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(RedisWaits::filter);
        registration.setName("redisWaitsFilter");
        registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER - 1);
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
        return registration;
    }

    /** Spring Session 필터 바로 다음 — Spring Security 필터에서 끝나는 요청(구글 연결 등)이 세션을 읽을 때도 거치게 */
    @Bean
    public FilterRegistrationBean<SessionLifetimeFilter> sessionLifetimeFilter(Clock clock) {
        FilterRegistrationBean<SessionLifetimeFilter> registration =
            new FilterRegistrationBean<>(new SessionLifetimeFilter(clock, MAX_AGE, Duration.ofSeconds(IDLE_SECONDS)));
        registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER + 1);
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
        return registration;
    }

    /** 만든 시각이 없는 본문 = 이미 끝낸 세션에 늦게 쓴 조각 → 없는 세션 (그대로 읽으면 예외가 나 500이 된다, {@link EndedSessions}) */
    @Bean
    public static SessionRepositoryCustomizer<RedisIndexedSessionRepository> endedSessionsAreAbsent() {
        RedisSessionMapper mapper = new RedisSessionMapper();
        return sessions -> sessions.setRedisSessionMapper((id, body) -> body.containsKey(EndedSessions.CREATION_TIME) ? mapper.apply(id, body) : null);
    }

    @Bean
    public static ConfigureRedisAction configureRedisAction() {
        return ConfigureRedisAction.NO_OP;
    }
}
