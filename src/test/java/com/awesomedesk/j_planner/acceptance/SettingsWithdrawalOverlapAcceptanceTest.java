package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.api.v1.settings.SettingsService;
import com.awesomedesk.j_planner.api.v1.user.DormantAccounts;
import com.awesomedesk.j_planner.common.auth.SessionLifetimeFilter;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * 설정 저장(PATCH /settings)과 탈퇴(DELETE /me)가 겹쳐도 탈퇴가 끝나고 회원의 설정이 남지 않는다 — 실제 MySQL (US-26·37, #333).
 * <p>
 * 저장과 탈퇴·휴면 4년 삭제는 모두 user_settings를 먼저 잠근다 — 늦은 쪽이 거기서 기다리므로 서로 기다리는 일(교착)이 없다.
 * 순서는 시간으로 짐작하지 않고 MySQL의 잠금 대기 기록에서 확인한다. 기록을 볼 권한이 없으면 통과가 아니라 '건너뜀'이 된다 (qa-env.sh test는 root).
 * <p>
 * 로그인 확인을 지난 뒤 회원이 없어졌으면 401 UNAUTHENTICATED, 회원은 있는데 설정 행만 없으면 서버 문제이므로 500이다 (PO #333).
 * 주간 Todo 추가가 탈퇴와 겹친 경우와, 겹친 요청이 끝난 뒤 로그인 세션이 Redis에 남는지도 여기서 본다.
 * 이름에 '지금 동작'이 붙은 테스트는 바람직해서가 아니라 확인된 그대로를 적은 것이다 — 고치기로 하면 그 기대값부터 바꾼다.
 * 명세에 없는 500도 그대로 받아 비교하려고 명세 자동 대조가 없는 MockMvc를 쓴다.
 */
@DisplayName("US-26·37 설정 저장과 탈퇴가 겹침 (#333)")
class SettingsWithdrawalOverlapAcceptanceTest extends AcceptanceTest {

    private static final String SETTINGS = "/api/v1/settings";
    private static final String ME = "/api/v1/me";
    private static final String TODOS = "/api/v1/todos";
    /** 2026-09-20(일) ~ 26(토) */
    private static final String WEEK_TODO = "{\"title\":\"주간\",\"type\":\"WEEK\",\"startDate\":\"2026-09-20\",\"endDate\":\"2026-09-26\"}";
    private static final String EMAIL = "leaving@test.local";
    private static final String PW = "member-password-123";
    private static final String DARK = "{\"darkMode\":true}";
    private static final String DARK_AND_SIDEBAR = """
        {"darkMode":true,"sidebarItems":[{"type":"MEMO","visible":false},{"type":"TODO","visible":true},
         {"type":"DDAY","visible":true},{"type":"DIARY","visible":true}]}
        """;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    @Qualifier("springSessionRepositoryFilter")
    private Filter sessionFilter;

    @Autowired
    private FilterRegistrationBean<SessionLifetimeFilter> lifetimeFilter;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private SettingsService settingsService;

    @Autowired
    private DormantAccounts dormancy;

    private final JsonMapper json = JsonMapper.builder().build();
    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    private long member;
    private Browser leaving;
    private Browser otherDevice;

    @BeforeEach
    void memberReadyToLeave() throws Exception {
        member = createUser(EMAIL);
        setPassword(member, PW);
        leaving = login("203.0.113.50");
        otherDevice = login("203.0.113.51");
        leaving.postJson(ME + "/reauth", "{\"password\":\"" + PW + "\"}").andExpect(status().isNoContent());
    }

    /** 실패해도 잠금은 이미 풀렸다. 남은 요청이 다음 테스트의 데이터를 바꾸지 않게 끝까지 기다린다 */
    @AfterEach
    void waitForRemainingRequests() throws InterruptedException {
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).as("남은 요청이 끝남").isTrue();
    }

    @Test
    @DisplayName("저장 먼저: 탈퇴는 저장이 끝나길 기다렸다가 저장된 설정까지 지운다")
    void savedFirst() throws Exception {
        assertDeletedAfterSave(DARK, "user_settings");
    }

    @Test
    @DisplayName("저장 먼저(사이드바까지): 저장이 새로 넣은 사이드바 행도 남지 않는다")
    void sidebarSavedFirst() throws Exception {
        assertDeletedAfterSave(DARK_AND_SIDEBAR, "user_settings");
    }

    @Test
    @DisplayName("탈퇴 먼저: 이미 로그인 확인을 지난 저장은 탈퇴를 기다린 뒤 401 UNAUTHENTICATED, 설정을 다시 만들지 않는다")
    void withdrawalFirst() throws Exception {
        Browser passedLoginCheck = new Browser(web(), "203.0.113.52").withCsrf();
        AtomicReference<Future<Integer>> withdrawal = new AtomicReference<>();
        AtomicReference<Future<String>> save = new AtomicReference<>();

        transaction.executeWithoutResult(status -> {
            // 탈퇴가 설정 행을 지운 뒤, 커밋하기 전에 멈추게 한다 (categories는 user_settings 다음에 지운다)
            jdbc.queryForList("SELECT category_id FROM categories WHERE user_id = ? FOR UPDATE", member);
            waitingTables(); // 권한이 없으면 요청을 보내기 전에 건너뛴다
            withdrawal.set(withdraw());
            awaitWaiting(withdrawal.get(), "categories");
            // 탈퇴가 로그인을 먼저 끝내므로, 그 전에 로그인 확인을 지난 요청은 회원을 직접 넣어 만든다
            save.set(executor.submit(() -> send(passedLoginCheck, patch(SETTINGS).content(DARK_AND_SIDEBAR), member)));
            awaitWaiting(save.get(), "categories", "user_settings");
        });

        assertThat(await(withdrawal.get())).as("탈퇴").isEqualTo(204);
        assertThat(await(save.get())).as("저장").isEqualTo("401 UNAUTHENTICATED");
        assertMemberGone();
    }

    @Test
    @DisplayName("교착 없음(HTTP): 사이드바 저장이 설정을 잠그고 진행 중일 때 온 탈퇴는 설정에서 기다린다 — 저장 200, 탈퇴 204, 남은 행 없음")
    void noDeadlock() throws Exception {
        overlapSaveWithWithdrawal(otherDevice);
    }

    @Test
    @DisplayName("교착 없음: 저장이 설정을 잠근 직후 탈퇴가 오고, 그 뒤 저장이 사이드바를 바꿔도 둘 다 성공한다")
    void noDeadlockRightAfterLock() throws Exception {
        assertBothSucceed(this::withdraw, 204);
    }

    @Test
    @DisplayName("교착 없음: 휴면 4년 뒤 삭제도 설정을 먼저 잠근다 — 진행 중인 사이드바 저장을 기다렸다가 모두 지운다")
    void dormantDeletion() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        jdbc.update("INSERT INTO dormant_profiles (user_id, email, name, moved_at) VALUES (?, ?, '회원', ?)", member, EMAIL, now.minusYears(4));
        jdbc.update("UPDATE users SET email = NULL, name = NULL, status = 'DORMANT', dormant_at = ? WHERE user_id = ?", now.minusYears(4), member);

        assertBothSucceed(() -> executor.submit(() -> dormancy.deleteDormant(member, now)), true);
        assertThat(count("dormant_profiles", member)).as("dormant_profiles").isZero();
    }

    @Test
    @DisplayName("회원이 없어졌으면 설정 조회·저장, 주간 Todo 추가는 401 UNAUTHENTICATED")
    void memberGone() throws Exception {
        leaving.perform(delete(ME)).andExpect(status().isNoContent());

        assertSettingsUsers("401 UNAUTHENTICATED");
        assertThat(count("todos", member)).as("todos").isZero();
    }

    @Test
    @DisplayName("회원은 있는데 설정 행만 없으면 로그인 문제가 아니라 서버 문제 — 500 INTERNAL_ERROR 그대로")
    void onlySettingsMissing() throws Exception {
        jdbc.update("DELETE FROM sidebar_items WHERE user_id = ?", member);
        jdbc.update("DELETE FROM user_settings WHERE user_id = ?", member);

        assertSettingsUsers("500 INTERNAL_ERROR");
        otherDevice.get(ME).andExpect(status().isOk());
    }

    @Test
    @DisplayName("회원과 설정이 있으면 설정 조회·저장, 주간 Todo 추가는 그대로 된다")
    void memberWithSettings() throws Exception {
        otherDevice.get(SETTINGS).andExpect(status().isOk());
        otherDevice.perform(patch(SETTINGS).contentType(MediaType.APPLICATION_JSON).content(DARK)).andExpect(status().isOk());
        otherDevice.postJson(TODOS, WEEK_TODO).andExpect(status().isCreated());
    }

    /** 회원 설정을 읽는 세 API. 로그인 확인을 지난 요청이 되도록 회원을 직접 넣는다 */
    private void assertSettingsUsers(String expected) throws Exception {
        Browser browser = new Browser(web(), "203.0.113.53").withCsrf();
        assertThat(send(browser, get(SETTINGS), member)).as("설정 조회").isEqualTo(expected);
        assertThat(send(browser, patch(SETTINGS).content(DARK), member)).as("설정 저장").isEqualTo(expected);
        assertThat(send(browser, post(TODOS).content(WEEK_TODO), member)).as("주간 Todo").isEqualTo(expected);
    }

    // ------------------------------------------------------------------ 주간 Todo 추가와 탈퇴

    @Test
    @DisplayName("주간 Todo 먼저: 추가는 201, 탈퇴는 커밋을 기다렸다가 그 Todo까지 지운다")
    void todoFirst() throws Exception {
        Future<Integer> withdrawal = transaction.execute(status -> {
            waitingTables();
            assertThat(addWeekTodo(otherDevice, null)).as("주간 Todo").isEqualTo("201");
            Future<Integer> sent = withdraw();
            awaitWaiting(sent, "todos");
            return sent;
        });

        assertThat(await(withdrawal)).as("탈퇴").isEqualTo(204);
        assertMemberGone();
    }

    @Test
    @DisplayName("주간 Todo가 시작된(설정을 읽은) 뒤 탈퇴가 끝남: 추가는 409 CONFLICT, Todo는 남지 않는다")
    void withdrawalEndsAfterTodoStarted() throws Exception {
        Browser passedLoginCheck = new Browser(web(), "203.0.113.54").withCsrf();

        transaction.executeWithoutResult(status -> {
            settingsService.weekStartDay(member); // 추가가 처음 하는 조회 — 이 뒤로는 탈퇴 전 데이터가 보인다
            assertThat(await(withdraw())).as("탈퇴").isEqualTo(204);
            assertThat(addWeekTodo(passedLoginCheck, member)).as("주간 Todo").isEqualTo("409 CONFLICT");
            status.setRollbackOnly();
        });

        assertMemberGone();
    }

    @Test
    @DisplayName("탈퇴가 카테고리까지 지우고 커밋하기 전에 온 주간 Todo: 기다렸다가 409 CONFLICT, Todo는 남지 않는다")
    void todoDuringWithdrawal() throws Exception {
        assertThat(todoWhileWithdrawalWaits("password_credentials", "categories")).as("주간 Todo").isEqualTo("409 CONFLICT");
    }

    @Test
    @DisplayName("지금 동작: 탈퇴가 Todo만 지우고 카테고리를 지우기 전에 온 주간 Todo는 교착으로 취소돼 500, 탈퇴는 204, Todo는 남지 않는다")
    void todoRightAfterTodosDeleted() throws Exception {
        // 추가는 카테고리 행을 공유 잠금한 채 탈퇴가 잠근 todos 구간을 기다리고, 탈퇴는 그 카테고리를 지우려 한다 → MySQL 1213
        assertThat(todoWhileWithdrawalWaits("sidebar_items", "todos")).as("주간 Todo").isEqualTo("500 INTERNAL_ERROR");
    }

    /** 탈퇴를 {@code pausedAt}에서 멈추고 주간 Todo를 보내 {@code todoWaitsAt}에서 기다리는 것을 본 뒤 풀어 준다. Todo 추가의 응답 */
    private String todoWhileWithdrawalWaits(String pausedAt, String todoWaitsAt) throws Exception {
        Browser passedLoginCheck = new Browser(web(), "203.0.113.54").withCsrf();
        AtomicReference<Future<Integer>> withdrawal = new AtomicReference<>();
        AtomicReference<Future<String>> todo = new AtomicReference<>();

        transaction.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT user_id FROM " + pausedAt + " WHERE user_id = ? FOR UPDATE", member);
            waitingTables();
            withdrawal.set(withdraw());
            awaitWaiting(withdrawal.get(), pausedAt);
            todo.set(executor.submit(() -> addWeekTodo(passedLoginCheck, member)));
            awaitWaiting(todo.get(), pausedAt, todoWaitsAt);
        });

        assertThat(await(withdrawal.get())).as("탈퇴").isEqualTo(204);
        String response = await(todo.get());
        assertMemberGone();
        return response;
    }

    /** {@code userId}가 있으면 로그인 확인을 지난 것으로, 없으면 그 브라우저의 로그인으로 */
    private static String addWeekTodo(Browser browser, Long userId) {
        try {
            MockHttpServletRequestBuilder request = post(TODOS).contentType(MediaType.APPLICATION_JSON).content(WEEK_TODO);
            return result(browser.perform(userId == null ? request : request.with(as(userId))).andReturn().getResponse());
        } catch (Exception e) {
            throw new AssertionError("주간 Todo 요청 실패", e);
        }
    }

    // ------------------------------------------------------------------ 겹친 요청이 끝난 뒤의 로그인 세션

    @Test
    @DisplayName("다른 기기의 저장이 탈퇴와 겹침: 기기 목록은 비고 그 기기는 401. 지금 동작: 세션 본문은 Redis에 14일 남는다")
    void otherDeviceSession() throws Exception {
        String overlapped = sessionKey(otherDevice);
        String notOverlapped = sessionKey(leaving);
        overlapSaveWithWithdrawal(otherDevice);

        assertRowsGone();
        assertNoDevices();
        assertThat(redis.getExpire(notOverlapped)).as("겹치지 않은 세션 본문의 남은 시간(초)").isLessThanOrEqualTo(300);
        assertThat(access(otherDevice)).isEqualTo(ALL_401);
        assertBodyLeft(overlapped);
    }

    @Test
    @DisplayName("탈퇴한 브라우저의 다른 탭(같은 쿠키)의 저장이 겹침: 기기 목록은 비고 그 쿠키는 401. 지금 동작: 세션 본문은 Redis에 14일 남는다")
    void sameCookieSession() throws Exception {
        Browser tab = new Browser(web(), leaving.ip);
        tab.sid = leaving.sid;
        tab.xsrf = leaving.xsrf;
        String overlapped = sessionKey(tab);
        overlapSaveWithWithdrawal(tab);

        assertMemberGone();
        assertNoDevices();
        assertThat(access(tab)).isEqualTo(ALL_401);
        assertBodyLeft(overlapped);
    }

    @Test
    @DisplayName("로그인 17일째 기기의 저장이 탈퇴와 겹침: 기기 목록은 비고 1분 뒤부터 401. 지금 동작: 그 전 1분은 로그인된 것으로 통과한다(빈 목록만 보임)")
    void oldDeviceSession() throws Exception {
        clock.advance(Duration.ofDays(17)); // 16일이 지나면 요청마다 세션의 미사용 만료를 다시 쓴다 (SessionLifetimeFilter)
        leaving.postJson(ME + "/reauth", "{\"password\":\"" + PW + "\"}").andExpect(status().isNoContent());
        String overlapped = sessionKey(otherDevice);
        overlapSaveWithWithdrawal(otherDevice);

        assertRowsGone();
        assertNoDevices();
        for (String url : List.of(TODOS + "?date=" + TODAY, ME + "/sessions")) {
            MockHttpServletResponse response = otherDevice.get(url).andReturn().getResponse();
            assertThat(response.getStatus() + " " + response.getContentAsString()).as(url).isEqualTo("200 []");
        }
        // 회원 행을 읽거나 회원 설정이 필요한 요청은 이때도 막힌다
        assertThat(result(otherDevice.get(ME).andReturn().getResponse())).isEqualTo("401 UNAUTHENTICATED");
        assertThat(addWeekTodo(otherDevice, null)).isEqualTo("401 UNAUTHENTICATED");

        clock.advance(Duration.ofMinutes(1)); // 1분마다 회원을 다시 확인한다 (SessionPolicyInterceptor)
        assertThat(access(otherDevice)).as("1분 뒤").isEqualTo(ALL_401);
        assertThat(redis.getExpire(overlapped)).as("1분 뒤 세션 본문의 남은 시간(초)").isLessThanOrEqualTo(300);
        assertRowsGone();
    }

    /** 끝낸 세션의 본문은 5분 뒤 사라지지만, 그 세션으로 돌던 요청이 나중에 끝나면 만료를 다시 14일로 쓴다 (Spring Session). 로그인에는 쓸 수 없다 */
    private void assertBodyLeft(String key) {
        assertThat(redis.getExpire(key)).as("겹친 세션 본문의 남은 시간(초)").isGreaterThan(Duration.ofDays(13).toSeconds());
        assertThat(redis.opsForHash().keys(key)).as("남은 항목").contains("sessionAttr:jp.ip", "sessionAttr:jp.userAgent", "sessionAttr:SPRING_SECURITY_CONTEXT");
    }

    private static final Map<String, String> ALL_401 = Map.of(
        ME, "401 UNAUTHENTICATED", ME + "/sessions", "401 UNAUTHENTICATED", SETTINGS, "401 UNAUTHENTICATED",
        TODOS + "?date=" + TODAY, "401 UNAUTHENTICATED", "POST " + TODOS, "401 UNAUTHENTICATED");

    /** 그 기기의 쿠키로 보낸 요청들의 응답 */
    private static Map<String, String> access(Browser device) throws Exception {
        Map<String, String> responses = new LinkedHashMap<>();
        for (String url : List.of(ME, ME + "/sessions", SETTINGS, TODOS + "?date=" + TODAY)) {
            responses.put(url, result(device.get(url).andReturn().getResponse()));
        }
        responses.put("POST " + TODOS, addWeekTodo(device, null));
        return responses;
    }

    /** 탈퇴한 회원의 기기 목록 API와 Redis의 회원별 세션 찾기가 모두 비었다. 그 이메일로 로그인도 안 된다 */
    private void assertNoDevices() throws Exception {
        Browser browser = new Browser(web(), "203.0.113.55").withCsrf();
        assertThat(browser.perform(get(ME + "/sessions").with(as(member))).andReturn().getResponse().getContentAsString()).as("기기 목록").isEqualTo("[]");
        assertThat(redis.keys("jp:session:index:*:" + member)).as("회원별 세션 찾기").isEmpty();
        browser.login(EMAIL, PW).andExpect(status().isUnauthorized());
    }

    /** 그 브라우저의 세션 본문이 있는 Redis 키. 쿠키 값 = 세션 ID의 Base64 */
    private String sessionKey(Browser browser) {
        String key = "jp:session:sessions:" + new String(Base64.getDecoder().decode(browser.sid.getValue()), StandardCharsets.UTF_8);
        assertThat(redis.hasKey(key)).as("세션 본문이 있음").isTrue();
        return key;
    }

    // ------------------------------------------------------------------ 순서 만들기

    /** 저장을 마쳤지만 커밋하지 않은 채 탈퇴를 보내, 탈퇴가 {@code table}에서 기다리는 것을 보고 커밋한다 */
    private void assertDeletedAfterSave(String body, String table) throws Exception {
        Future<Integer> withdrawal = transaction.execute(status -> {
            waitingTables();
            assertThat(settingsService.update(member, json.readTree(body)).darkMode()).isTrue();
            Future<Integer> sent = withdraw();
            awaitWaiting(sent, table);
            return sent;
        });

        assertThat(await(withdrawal)).as("탈퇴").isEqualTo(204);
        assertMemberGone();
    }

    /** 저장이 설정 행을 잠근 직후 {@code deletion}을 보내고, 저장이 사이드바까지 바꾼 뒤 커밋한다. 한쪽이 취소되면 예외로 실패한다 */
    private <T> void assertBothSucceed(Supplier<Future<T>> deletion, T expected) throws Exception {
        Future<T> deleted = transaction.execute(status -> {
            jdbc.queryForList("SELECT user_id FROM user_settings WHERE user_id = ? FOR UPDATE", member);
            waitingTables();
            Future<T> sent = deletion.get();
            awaitWaiting(sent, "user_settings");
            assertThat(settingsService.update(member, json.readTree(DARK_AND_SIDEBAR)).darkMode()).isTrue();
            return sent;
        });

        assertThat(await(deleted)).as("삭제").isEqualTo(expected);
        assertMemberGone();
    }

    /** {@code device}의 사이드바 저장이 진행 중일 때 탈퇴가 로그인을 모두 끝내고 설정에서 기다린다. 저장이 먼저, 탈퇴가 나중에 끝난다 */
    private void overlapSaveWithWithdrawal(Browser device) {
        AtomicReference<Future<Integer>> save = new AtomicReference<>();
        AtomicReference<Future<Integer>> withdrawal = new AtomicReference<>();

        transaction.executeWithoutResult(status -> {
            // 저장이 설정 행을 쓴 뒤 사이드바를 지우려다 멈추게 한다
            jdbc.queryForList("SELECT user_id FROM sidebar_items WHERE user_id = ? FOR UPDATE", member);
            waitingTables();
            save.set(executor.submit(() -> device.perform(patch(SETTINGS).contentType(MediaType.APPLICATION_JSON).content(DARK_AND_SIDEBAR))
                .andReturn().getResponse().getStatus()));
            awaitWaiting(save.get(), "sidebar_items");
            withdrawal.set(withdraw());
            awaitWaiting(withdrawal.get(), "sidebar_items", "user_settings"); // 탈퇴는 사이드바를 잠그지 않은 채 설정을 기다린다
        });

        assertThat(await(save.get())).as("저장").isEqualTo(200);
        assertThat(await(withdrawal.get())).as("탈퇴").isEqualTo(204);
    }

    private void assertMemberGone() throws Exception {
        assertRowsGone();
        otherDevice.get(SETTINGS).andExpect(status().isUnauthorized());
    }

    private void assertRowsGone() {
        for (String table : List.of("users", "todos", "user_settings", "sidebar_items", "categories", "password_credentials")) {
            assertThat(count(table, member)).as(table).isZero();
        }
        assertThat(count("user_settings", ADMIN_ID)).as("다른 회원의 설정").isEqualTo(1);
        assertThat(count("sidebar_items", ADMIN_ID)).as("다른 회원의 사이드바").isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE user_id = ? AND event = 'ACCOUNT_DELETED'", Integer.class, member))
            .as("감사 기록 ACCOUNT_DELETED").isEqualTo(1);
    }

    private int count(String table, long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE user_id = ?", Integer.class, userId);
    }

    private void awaitWaiting(Future<?> request, String... tables) {
        Set<String> expected = new TreeSet<>(List.of(tables));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Set<String> last = waitingTables();
        while (!last.equals(expected)) {
            assertThat(request.isDone()).as("요청이 잠금을 기다리지 않고 끝남").isFalse();
            assertThat(System.nanoTime()).as("10초 안에 %s 대기를 보지 못함. 마지막 기록: %s", expected, last).isLessThan(deadline);
            pause();
            last = waitingTables();
        }
    }

    /** 지금 잠금을 기다리는 요청들이 기다리는 테이블 (이 테스트 DB만) */
    private Set<String> waitingTables() {
        try {
            return new TreeSet<>(jdbc.queryForList("""
                SELECT DISTINCT l.OBJECT_NAME
                  FROM performance_schema.data_lock_waits w
                  JOIN performance_schema.data_locks l
                    ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                 WHERE l.OBJECT_SCHEMA = DATABASE()
                """, String.class));
        } catch (DataAccessException e) {
            // 1142 = 테이블 권한 없음
            Assumptions.assumeFalse(NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql && sql.getErrorCode() == 1142,
                "잠금 대기 기록을 볼 권한이 없어 순서를 확인할 수 없음 — qa-env.sh test에서 실행");
            throw e;
        }
    }

    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("기다리다 중단됨", e);
        }
    }

    // ------------------------------------------------------------------ 요청

    private Future<Integer> withdraw() {
        Callable<Integer> request = () -> leaving.perform(delete(ME)).andReturn().getResponse().getStatus();
        return executor.submit(request);
    }

    /** 그 회원으로 로그인 확인을 지난 요청의 "상태 코드 오류 코드" */
    private static String send(Browser browser, MockHttpServletRequestBuilder request, long userId) throws Exception {
        MockHttpServletResponse response = browser.perform(request.with(as(userId)).contentType(MediaType.APPLICATION_JSON)).andReturn().getResponse();
        return result(response);
    }

    /** 성공이면 상태 코드만, 실패면 "상태 코드 오류 코드" */
    private static String result(MockHttpServletResponse response) throws Exception {
        return response.getStatus() < 400 ? String.valueOf(response.getStatus())
            : response.getStatus() + " " + JsonPath.read(response.getContentAsString(), "$.code");
    }

    private static <T> T await(Future<T> call) {
        try {
            return call.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("요청이 끝나지 않았거나 실패함", e);
        }
    }

    private Browser login(String ip) throws Exception {
        Browser browser = new Browser(web(), ip).withCsrf();
        browser.login(EMAIL, PW).andExpect(status().isOk());
        return browser;
    }

    private MockMvc web() {
        DefaultMockMvcBuilder builder = MockMvcBuilders.webAppContextSetup(context);
        return builder.addFilters(sessionFilter, lifetimeFilter.getFilter()).apply(springSecurity()).build();
    }
}
