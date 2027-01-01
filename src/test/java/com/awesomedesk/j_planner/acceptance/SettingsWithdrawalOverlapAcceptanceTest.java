package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.api.v1.settings.SettingsService;
import jakarta.servlet.Filter;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * 설정 저장(PATCH /settings)과 탈퇴(DELETE /me)가 겹쳐도 탈퇴가 끝나고 회원의 설정이 남지 않는다 — 실제 MySQL (US-26·37, #333).
 * <p>
 * 잠그는 순서: 저장은 user_settings → (사이드바를 바꿀 때) sidebar_items, 탈퇴는 sidebar_items → user_settings → categories → … → users.
 * 순서는 시간으로 짐작하지 않고 MySQL의 잠금 대기 기록에서 확인한다. 기록을 볼 권한이 없으면 통과가 아니라 '건너뜀'이 된다 (qa-env.sh test는 root).
 * <p>
 * 탈퇴한 회원의 저장이 받는 오류 코드는 기획에 없어 '성공이 아님'까지만 본다. 지금 코드는 설정 행이 없으면 500이다.
 * 명세에 없는 500도 그대로 받아 비교하려고 명세 자동 대조가 없는 MockMvc를 쓴다.
 */
@DisplayName("US-26·37 설정 저장과 탈퇴가 겹침 (#333)")
class SettingsWithdrawalOverlapAcceptanceTest extends AcceptanceTest {

    private static final String SETTINGS = "/api/v1/settings";
    private static final String ME = "/api/v1/me";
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
    private TransactionTemplate transaction;

    @Autowired
    private SettingsService settingsService;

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
        assertDeletedAfterSave(DARK_AND_SIDEBAR, "sidebar_items");
    }

    @Test
    @DisplayName("탈퇴 먼저: 이미 로그인 확인을 지난 저장은 탈퇴를 기다린 뒤 실패하고 설정을 다시 만들지 않는다")
    void withdrawalFirst() throws Exception {
        Browser passedLoginCheck = new Browser(web(), "203.0.113.52").withCsrf();
        AtomicReference<Future<Integer>> withdrawal = new AtomicReference<>();
        AtomicReference<Future<Integer>> save = new AtomicReference<>();

        transaction.executeWithoutResult(status -> {
            // 탈퇴가 설정 행을 지운 뒤, 커밋하기 전에 멈추게 한다 (categories는 user_settings 다음에 지운다)
            jdbc.queryForList("SELECT category_id FROM categories WHERE user_id = ? FOR UPDATE", member);
            waitingTables(); // 권한이 없으면 요청을 보내기 전에 건너뛴다
            withdrawal.set(withdraw());
            awaitWaiting(withdrawal.get(), "categories");
            // 탈퇴가 로그인을 먼저 끝내므로, 그 전에 로그인 확인을 지난 요청은 회원을 직접 넣어 만든다
            save.set(executor.submit(() -> passedLoginCheck.perform(patch(SETTINGS).with(as(member))
                .contentType(MediaType.APPLICATION_JSON).content(DARK_AND_SIDEBAR)).andReturn().getResponse().getStatus()));
            awaitWaiting(save.get(), "categories", "user_settings");
        });

        assertThat(await(withdrawal.get())).as("탈퇴").isEqualTo(204);
        assertThat(await(save.get())).as("저장은 성공이 아님").isGreaterThanOrEqualTo(400);
        assertMemberGone();
    }

    @Test
    @DisplayName("서로 기다림: 사이드바 저장은 설정을, 탈퇴는 사이드바를 먼저 잠근 상태 — 저장이 실패하더라도 탈퇴는 끝난다")
    void deadlock() throws Exception {
        AtomicReference<Future<Integer>> withdrawal = new AtomicReference<>();
        try {
            transaction.executeWithoutResult(status -> {
                // 저장이 설정 행을 잠근 직후
                jdbc.queryForList("SELECT user_id FROM user_settings WHERE user_id = ? FOR UPDATE", member);
                waitingTables();
                withdrawal.set(withdraw());
                awaitWaiting(withdrawal.get(), "user_settings"); // 사이드바는 이미 지웠고 설정을 기다린다
                settingsService.update(member, json.readTree(DARK_AND_SIDEBAR)); // 탈퇴가 잠근 사이드바를 지우려 한다
            });
        } catch (ConcurrencyFailureException e) {
            // MySQL이 저장 쪽을 취소함 — 괜찮다. 탈퇴 쪽이 취소되면 아래에서 실패한다
        }

        assertThat(await(withdrawal.get())).as("탈퇴").isEqualTo(204);
        assertMemberGone();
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

    private void assertMemberGone() throws Exception {
        for (String table : List.of("users", "user_settings", "sidebar_items", "categories", "password_credentials")) {
            assertThat(count(table, member)).as(table).isZero();
        }
        assertThat(count("user_settings", ADMIN_ID)).as("다른 회원의 설정").isEqualTo(1);
        assertThat(count("sidebar_items", ADMIN_ID)).as("다른 회원의 사이드바").isEqualTo(4);
        otherDevice.get(SETTINGS).andExpect(status().isUnauthorized());
    }

    private int count(String table, long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE user_id = ?", Integer.class, userId);
    }

    private void awaitWaiting(Future<Integer> request, String... tables) {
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
        return builder.addFilters(sessionFilter).apply(springSecurity()).build();
    }
}
