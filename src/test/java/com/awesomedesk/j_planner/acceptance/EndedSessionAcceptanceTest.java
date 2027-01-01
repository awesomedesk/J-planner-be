package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.api.v1.user.DormantAccounts;
import com.awesomedesk.j_planner.common.auth.SessionLifetimeFilter;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.data.redis.connection.DataType;
import org.springframework.http.MediaType;
import org.springframework.session.data.redis.RedisIndexedSessionRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * 한 번 끝낸 로그인은, 그 세션으로 돌던 요청이 나중에 끝나도 되살아나지 않는다 (08 13-1, US-34·35·37·38·43, #333).
 * <p>
 * Spring Session은 요청이 끝날 때 세션의 바뀐 값만 Redis에 쓴다. 그 사이 세션을 끝냈으면 지운 키가 다시 생길 수 있다 —
 * 로그인 16일 뒤부터는 만료 길이도 요청마다 쓰므로({@link SessionLifetimeFilter}) 로그인까지 되살아났다.
 * 순서는 시간으로 짐작하지 않는다: 끝날 기기의 요청이 처리를 마치고 응답을 쓰기 직전에 멈춘 동안 로그아웃을 끝낸다.
 */
@DisplayName("US-34·37 끝낸 로그인은 늦게 끝난 요청으로 되살아나지 않음 (#333)")
class EndedSessionAcceptanceTest extends AcceptanceTest {

    private static final String ME = "/api/v1/me";
    private static final String TODOS = "/api/v1/todos?date=" + TODAY;
    private static final String EMAIL = "devices@test.local";
    private static final String PW = "member-password-123";
    private static final String NEW_PW = "brand-new-password-678";
    private static final String INDEX = "jp:session:index:org.springframework.session.FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME:";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    @Qualifier("springSessionRepositoryFilter")
    private Filter sessionFilter;

    @Autowired
    private FilterRegistrationBean<SessionLifetimeFilter> lifetimeFilter;

    @Autowired
    private RedisIndexedSessionRepository sessions;

    @Autowired
    private DormantAccounts dormancy;

    /** 다음 응답을 쓰기 직전에 한 번 실행할 일 */
    private final AtomicReference<Step> beforeResponse = new AtomicReference<>();
    private MockMvc web;
    private long member;
    /** 로그아웃될 기기 */
    private Browser other;
    /** 로그아웃시키는 기기 */
    private Browser mine;

    @BeforeEach
    void setUpWeb() {
        Filter pause = (request, response, chain) -> chain.doFilter(request, new BeforeWriting((HttpServletResponse) response));
        DefaultMockMvcBuilder builder = MockMvcBuilders.webAppContextSetup(context);
        web = builder.addFilters(sessionFilter, lifetimeFilter.getFilter(), pause).apply(springSecurity()).build();
    }

    @ParameterizedTest(name = "{1} · 로그인 {0}일째")
    @CsvSource({
        "0, PASSWORD_CHANGE", "17, PASSWORD_CHANGE", "0, PASSWORD_RESET", "17, PASSWORD_RESET", "0, EMAIL_CHANGE", "17, EMAIL_CHANGE",
        "0, ONE_DEVICE", "17, ONE_DEVICE", "0, OTHER_DEVICES", "17, OTHER_DEVICES", "0, LOGOUT_OTHER_TAB", "17, LOGOUT_OTHER_TAB",
        "0, WITHDRAWAL", "17, WITHDRAWAL", "0, ELEVENTH_DEVICE", "17, ELEVENTH_DEVICE", "0, DORMANT", "17, DORMANT",
        "0, ADMIN_DELETES_KEYS", "17, ADMIN_DELETES_KEYS"
    })
    @DisplayName("끝낸 로그인이 되살아나지 않는다")
    void staysEnded(int days, Ending ending) throws Exception {
        twoDevices(days);
        String ended = sessionId(other);

        List<String> leftByEnding = new ArrayList<>();
        beforeResponse.set(() -> {
            end(ending);
            leftByEnding.addAll(keysOf(ended));
        });
        int late = other.get(TODOS).andReturn().getResponse().getStatus();
        assertThat(beforeResponse.get()).as("응답 직전에 끝냄").isNull();
        // 어드민은 만료 예정표를 건드리지 않는다 (07 11-6-1) — 로그인할 때 적힌 칸은 남지만 세션을 되살리지 못하고 만료 때 지워진다
        assertThat(leftByEnding).as("끝낸 직후 남은 키").allMatch(key -> ending == Ending.ADMIN_DELETES_KEYS && key.startsWith("jp:session:expirations:"));

        List<String> keys = keysOf(ended);
        boolean listed = sessions.findByPrincipalName(String.valueOf(member)).containsKey(ended);
        int rightAfter = statusOf(ended);
        clock.advance(Duration.ofMinutes(2)); // 1분마다 하는 회원 확인을 지나서도
        int later = statusOf(ended);
        assertSoftly(softly -> {
            softly.assertThat(late).as("돌던 요청").isEqualTo(200);
            softly.assertThat(keys).as("끝낸 뒤 Redis에 다시 생긴 키").isSubsetOf(leftByEnding);
            softly.assertThat(listed).as("기기 목록에 보임").isFalse();
            softly.assertThat(rightAfter).as("그 기기의 다음 요청").isEqualTo(401);
            softly.assertThat(later).as("2분 뒤 요청").isEqualTo(401);
        });
    }

    @ParameterizedTest(name = "로그인 {0}일째")
    @CsvSource({"0, 14", "17, 13"})
    @DisplayName("끝내지 않은 로그인은 그대로 이어지고 만료도 그대로다 (미사용 14일, 로그인부터 30일)")
    void aliveSessionIsKept(int days, int expiresInDays) throws Exception {
        twoDevices(days);
        String alive = sessionId(other);
        beforeResponse.set(() -> mine.get(ME).andExpect(status().isOk()));
        other.get(TODOS).andExpect(status().isOk());

        assertThat(keysOf(alive)).contains("jp:session:sessions:" + alive, "jp:session:sessions:expires:" + alive, INDEX + member);
        assertThat(redis.getExpire("jp:session:sessions:expires:" + alive)).isBetween(
            Duration.ofDays(expiresInDays).toSeconds() - 60, Duration.ofDays(expiresInDays).toSeconds());
        clock.advance(Duration.ofMinutes(2));
        assertThat(statusOf(alive)).isEqualTo(200);
        assertThat(sessions.findByPrincipalName(String.valueOf(member))).containsKey(alive).hasSize(2);
    }

    @Test
    @DisplayName("겹치지 않아도 끝낸 세션의 본문은 바로 지워진다 (IP·브라우저 정보가 남지 않음)")
    void bodyIsDeletedAtOnce() throws Exception {
        twoDevices(0);
        String ended = sessionId(other);
        end(Ending.OTHER_DEVICES);

        assertThat(keysOf(ended)).isEmpty();
    }

    // ------------------------------------------------------------------ 로그인을 끝내는 방법

    enum Ending {
        PASSWORD_CHANGE, PASSWORD_RESET, EMAIL_CHANGE, ONE_DEVICE, OTHER_DEVICES, LOGOUT_OTHER_TAB, WITHDRAWAL, ELEVENTH_DEVICE, DORMANT, ADMIN_DELETES_KEYS
    }

    private void end(Ending ending) throws Exception {
        switch (ending) {
            case PASSWORD_CHANGE -> mine.perform(put(ME + "/password").contentType(MediaType.APPLICATION_JSON).content("{\"newPassword\":\"" + NEW_PW + "\"}"))
                .andExpect(status().isNoContent());
            case PASSWORD_RESET -> {
                Browser browser = new Browser(web, "203.0.113.70").withCsrf();
                browser.postJson("/api/v1/auth/password/forgot", "{\"email\":\"" + EMAIL + "\"}").andExpect(status().isAccepted());
                browser.postJson("/api/v1/auth/password/reset", "{\"token\":\"" + token(EMAIL, "RESET") + "\",\"newPassword\":\"" + NEW_PW + "\"}")
                    .andExpect(status().isNoContent());
            }
            case EMAIL_CHANGE -> {
                String email = "moved@test.local";
                mine.perform(put(ME + "/email").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\"}")).andExpect(status().isAccepted());
                new Browser(web, "203.0.113.70").withCsrf().postJson(ME + "/email/verify", "{\"token\":\"" + token(email, "EMAIL_CHANGE") + "\"}")
                    .andExpect(status().isNoContent());
            }
            case ONE_DEVICE -> {
                List<String> others = read(mine.get(ME + "/sessions"), "$[?(@.current == false)].id");
                assertThat(others).hasSize(1);
                mine.perform(delete(ME + "/sessions/" + others.getFirst())).andExpect(status().isNoContent());
            }
            case OTHER_DEVICES -> mine.perform(delete(ME + "/sessions")).andExpect(status().isNoContent());
            case LOGOUT_OTHER_TAB -> {
                Browser tab = new Browser(web, other.ip);
                tab.sid = other.sid;
                tab.xsrf = other.xsrf;
                tab.postJson("/api/v1/auth/logout", "").andExpect(status().isNoContent());
            }
            case WITHDRAWAL -> mine.perform(delete(ME)).andExpect(status().isNoContent());
            case ELEVENTH_DEVICE -> {
                for (int i = 0; i < 9; i++) {
                    login("203.0.113." + (80 + i));
                }
            }
            case DORMANT -> {
                LocalDateTime now = LocalDateTime.now(clock).withNano(0);
                jdbc.update("UPDATE users SET last_login_at = ?, dormant_notice_sent_at = ? WHERE user_id = ?", now.minusYears(1), now.minusDays(30), member);
                assertThat(dormancy.toDormant(member, now)).isTrue();
            }
            // 어드민의 모든 기기 로그아웃: 본문·만료 알림 키를 DEL하고 회원별 목록에서 뺀다 (07 11-6-1, admin ServiceSessionRemover)
            case ADMIN_DELETES_KEYS -> {
                for (Object id : sessions.getSessionRedisOperations().opsForSet().members(INDEX + member)) {
                    redis.delete(List.of("jp:session:sessions:" + id, "jp:session:sessions:expires:" + id));
                    sessions.getSessionRedisOperations().opsForSet().remove(INDEX + member, id);
                }
            }
        }
    }

    private String token(String email, String type) {
        String link = mailer.sentTo(email, type).getLast().link();
        return link.substring(link.indexOf("token=") + "token=".length());
    }

    // ------------------------------------------------------------------ 준비와 확인

    /** 다른 기기로 로그인하고 {@code days}일 뒤 이 기기로 로그인해 재인증까지 */
    private void twoDevices(int days) throws Exception {
        member = createUser(EMAIL);
        setPassword(member, PW);
        other = login("203.0.113.60");
        clock.advance(Duration.ofDays(days));
        mine = login("203.0.113.61");
        mine.postJson(ME + "/reauth", "{\"password\":\"" + PW + "\"}").andExpect(status().isNoContent());
    }

    private Browser login(String ip) throws Exception {
        Browser browser = new Browser(web, ip).withCsrf();
        browser.login(EMAIL, PW).andExpect(status().isOk());
        return browser;
    }

    /** 그 세션의 쿠키로 보낸 요청의 상태 코드 */
    private int statusOf(String sessionId) throws Exception {
        Browser browser = new Browser(web, other.ip);
        browser.sid = new jakarta.servlet.http.Cookie(Browser.SESSION_COOKIE,
            Base64.getEncoder().encodeToString(sessionId.getBytes(StandardCharsets.UTF_8)));
        return browser.get(TODOS).andReturn().getResponse().getStatus();
    }

    private static String sessionId(Browser browser) {
        return new String(Base64.getDecoder().decode(browser.sid.getValue()), StandardCharsets.UTF_8);
    }

    /**
     * 그 세션 ID가 이름에 있거나(본문·만료 알림) 안에 든(회원별 목록·만료 예정표) Redis 키.
     * 만료 예정표(expirations)는 10분 넘게 남은 칸만 본다 — 세션을 끝낼 때 Spring Session이 곧 사라질 칸(5분)에 ID를 적는다
     */
    private List<String> keysOf(String sessionId) {
        List<String> found = new ArrayList<>();
        long soon = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
        for (String key : redis.keys("jp:session:*")) {
            boolean expirations = key.startsWith("jp:session:expirations:");
            if (expirations && Long.parseLong(key.substring("jp:session:expirations:".length())) < soon) {
                continue;
            }
            if (key.contains(sessionId) || redis.type(key) == DataType.SET && sessions.getSessionRedisOperations().opsForSet().members(key).stream()
                .anyMatch(id -> String.valueOf(id).contains(sessionId))) {
                found.add(key);
            }
        }
        return found;
    }

    /** 처리를 마친 응답을 쓰기 직전에 {@link #beforeResponse}를 다른 스레드에서 끝까지 실행한다 */
    private class BeforeWriting extends HttpServletResponseWrapper {

        BeforeWriting(HttpServletResponse response) {
            super(response);
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            Step step = beforeResponse.getAndSet(null);
            if (step != null) {
                try {
                    CompletableFuture.runAsync(() -> {
                        try {
                            step.run();
                        } catch (Exception e) {
                            throw new AssertionError("응답 직전에 할 일이 실패함", e);
                        }
                    }).get(20, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError("응답 직전에 할 일이 끝나지 않음", e);
                }
            }
            return super.getOutputStream();
        }
    }

    private interface Step {
        void run() throws Exception;
    }
}
