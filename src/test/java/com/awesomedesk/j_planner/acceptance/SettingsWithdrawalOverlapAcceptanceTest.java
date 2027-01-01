package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.api.v1.settings.SettingsService;
import com.awesomedesk.j_planner.api.v1.user.DormantAccounts;
import com.awesomedesk.j_planner.common.auth.SessionLifetimeFilter;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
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
 * 저장과 탈퇴·휴면 4년 삭제는 모두 사이드바보다 user_settings를 먼저 잠그고, 작성 데이터를 쓰는 요청과 탈퇴는 모두 회원 행부터 잠근다 —
 * 늦은 쪽이 거기서 기다리므로 서로 기다리는 일(교착)이 없다.
 * 순서는 {@link LockWaits}로 확인한다.
 * <p>
 * 로그인 확인을 지난 뒤 회원이 없어졌으면 401 UNAUTHENTICATED, 회원은 있는데 설정 행만 없으면 서버 문제이므로 500이다 (PO #333).
 * Todo·일정·일기·메모·D-Day·카테고리의 추가·수정·삭제·순서 이동이 탈퇴와 겹친 경우와, 겹친 요청이 끝난 뒤 로그인 세션이 Redis에 남는지도 여기서 본다.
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

    /** {@link #prepareContents}가 만든 것들의 id */
    private final Map<String, Long> ids = new HashMap<>();
    private LockWaits locks;
    private long member;
    private Browser leaving;
    private Browser otherDevice;

    @BeforeEach
    void memberReadyToLeave() throws Exception {
        locks = new LockWaits(jdbc);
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
            locks.tables(); // 권한이 없으면 요청을 보내기 전에 건너뛴다
            withdrawal.set(withdraw());
            locks.await(withdrawal.get(), "categories");
            // 탈퇴가 로그인을 먼저 끝내므로, 그 전에 로그인 확인을 지난 요청은 회원을 직접 넣어 만든다
            save.set(executor.submit(() -> send(passedLoginCheck, patch(SETTINGS).content(DARK_AND_SIDEBAR), member)));
            locks.await(save.get(), "categories", "user_settings");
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
        LocalDateTime now = dormantFor4Years();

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

    // ------------------------------------------------------------------ 추가와 탈퇴

    @Test
    @DisplayName("주간 Todo가 시작된(설정을 읽은) 뒤 탈퇴가 끝남: 추가는 401 UNAUTHENTICATED, Todo는 남지 않는다")
    void withdrawalEndsAfterTodoStarted() throws Exception {
        Browser passedLoginCheck = new Browser(web(), "203.0.113.54").withCsrf();

        transaction.executeWithoutResult(status -> {
            settingsService.weekStartDay(member); // 추가가 처음 하는 조회 — 이 뒤로는 탈퇴 전 데이터가 보인다
            assertThat(await(withdraw())).as("탈퇴").isEqualTo(204);
            assertThat(addWeekTodo(passedLoginCheck, member)).as("주간 Todo").isEqualTo("401 UNAUTHENTICATED");
            status.setRollbackOnly();
        });

        assertMemberGone();
    }

    /** 탈퇴가 멈추는 곳: sidebar_items = 작성 데이터를 지운 뒤·카테고리를 지우기 전, password_credentials = 카테고리까지 지운 뒤 */
    @ParameterizedTest(name = "{1} (탈퇴가 {0}에서 멈춤)")
    @CsvSource(delimiter = '|', textBlock = """
        sidebar_items        | 주간 Todo
        password_credentials | 주간 Todo
        sidebar_items        | 일정
        password_credentials | 일정
        sidebar_items        | 일기
        sidebar_items        | 메모
        sidebar_items        | D-Day
        password_credentials | 카테고리
        """)
    @DisplayName("탈퇴 도중에 온 추가: 탈퇴를 기다렸다가 401 UNAUTHENTICATED, 탈퇴는 204, 남는 행 없음")
    void addDuringWithdrawal(String pausedAt, String what) throws Exception {
        assertThat(writeWhileDeletionWaits(pausedAt, what, this::withdraw, 204)).as(what).isEqualTo("401 UNAUTHENTICATED");
        assertMemberGone();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"주간 Todo", "일정", "일기", "메모", "D-Day"})
    @DisplayName("휴면 4년 뒤 삭제 도중에 온 추가: 기다렸다가 401 UNAUTHENTICATED, 삭제는 성공, 남는 행 없음")
    void addDuringDormantDeletion(String what) throws Exception {
        LocalDateTime now = dormantFor4Years();
        assertThat(writeWhileDeletionWaits("sidebar_items", what, () -> executor.submit(() -> dormancy.deleteDormant(member, now)), true))
            .as(what).isEqualTo("401 UNAUTHENTICATED");
        assertMemberGone();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"주간 Todo", "일정", "일기", "메모", "D-Day", "카테고리"})
    @DisplayName("추가가 먼저 저장되고 커밋하기 전에 온 탈퇴: 추가는 201, 탈퇴는 기다렸다가 그것까지 지운다")
    void addedFirst(String what) throws Exception {
        Future<Integer> withdrawal = transaction.execute(status -> {
            locks.tables();
            assertThat(write(otherDevice, what, null)).as(what).isEqualTo("201");
            Future<Integer> sent = withdraw();
            locks.await(sent, "users");
            return sent;
        });

        assertThat(await(withdrawal)).as("탈퇴").isEqualTo(204);
        assertMemberGone();
    }

    /** 카테고리 삭제는 그 카테고리의 일정·Todo를 한꺼번에 '미지정'으로 옮긴다 */
    @ParameterizedTest(name = "{1} (탈퇴가 {0}에서 멈춤)")
    @CsvSource(delimiter = '|', textBlock = """
        sidebar_items        | Todo 수정
        sidebar_items        | Todo 카테고리 바꿈
        sidebar_items        | Todo 삭제
        sidebar_items        | Todo 순서 이동
        sidebar_items        | 일정 수정
        sidebar_items        | 일정 삭제
        sidebar_items        | 일기 덮어쓰기
        sidebar_items        | 일기 삭제
        sidebar_items        | 메모 수정
        sidebar_items        | 메모 삭제
        sidebar_items        | D-Day 수정
        sidebar_items        | D-Day 삭제
        sidebar_items        | D-Day 순서 이동
        sidebar_items        | 카테고리 삭제
        password_credentials | 카테고리 삭제
        password_credentials | 카테고리 수정
        password_credentials | 카테고리 순서 이동
        """)
    @DisplayName("탈퇴 도중에 온 수정·삭제·순서 이동: 탈퇴를 기다렸다가 401 UNAUTHENTICATED, 탈퇴는 204, 남는 행 없음")
    void changeDuringWithdrawal(String pausedAt, String what) throws Exception {
        prepareContents();
        assertThat(writeWhileDeletionWaits(pausedAt, what, this::withdraw, 204)).as(what).isEqualTo("401 UNAUTHENTICATED");
        assertMemberGone();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Todo 수정", "Todo 삭제", "Todo 순서 이동", "일정 수정", "일정 삭제", "일기 덮어쓰기", "일기 삭제", "메모 수정", "메모 삭제",
        "D-Day 수정", "D-Day 삭제", "D-Day 순서 이동", "카테고리 삭제"})
    @DisplayName("휴면 4년 뒤 삭제 도중에 온 수정·삭제·순서 이동: 기다렸다가 401 UNAUTHENTICATED, 삭제는 성공, 남는 행 없음")
    void changeDuringDormantDeletion(String what) throws Exception {
        prepareContents();
        LocalDateTime now = dormantFor4Years();
        assertThat(writeWhileDeletionWaits("sidebar_items", what, () -> executor.submit(() -> dormancy.deleteDormant(member, now)), true))
            .as(what).isEqualTo("401 UNAUTHENTICATED");
        assertMemberGone();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Todo 수정", "Todo 카테고리 바꿈", "Todo 삭제", "Todo 순서 이동", "일정 수정", "일정 삭제", "일기 덮어쓰기", "일기 삭제", "메모 수정", "메모 삭제",
        "D-Day 수정", "D-Day 삭제", "D-Day 순서 이동", "카테고리 수정", "카테고리 삭제", "카테고리 순서 이동"})
    @DisplayName("수정·삭제·순서 이동이 먼저 되고 커밋하기 전에 온 탈퇴: 먼저 온 것은 성공, 탈퇴는 기다렸다가 모두 지운다")
    void changedFirst(String what) throws Exception {
        prepareContents();
        Future<Integer> withdrawal = transaction.execute(status -> {
            locks.tables();
            assertThat(write(otherDevice, what, null)).as(what).isIn("200", "204");
            Future<Integer> sent = withdraw();
            locks.await(sent, "users");
            return sent;
        });

        assertThat(await(withdrawal)).as("탈퇴").isEqualTo(204);
        assertMemberGone();
    }

    private void prepareContents() throws Exception {
        for (String name : List.of("공부", "운동")) {
            ids.put("카테고리 " + name, created("/api/v1/categories", "{\"name\":\"" + name + "\"}"));
        }
        String category = ",\"categoryId\":" + ids.get("카테고리 공부");
        for (String name : List.of("1", "2")) {
            ids.put("Todo " + name, created(TODOS, "{\"title\":\"할 일\",\"type\":\"DAY\",\"startDate\":\"2026-09-25\",\"endDate\":\"2026-09-25\"" + category + "}"));
            ids.put("D-Day " + name, created("/api/v1/ddays", "{\"title\":\"디데이\",\"targetDate\":\"2026-10-01\"}"));
        }
        ids.put("일정", created("/api/v1/schedules", "{\"title\":\"일정\",\"allDay\":false,\"start\":\"2026-09-25T10:00:00\",\"end\":\"2026-09-25T11:00:00\"" + category + "}"));
        ids.put("메모", created("/api/v1/memos", "{\"title\":\"메모\",\"content\":\"내용\"}"));
        assertThat(write(otherDevice, "일기", null)).isEqualTo("201");
    }

    private long created(String url, String json) throws Exception {
        return idOf(otherDevice.postJson(url, json).andExpect(status().isCreated()));
    }

    /** 삭제를 {@code pausedAt}에서 멈추고 쓰는 요청을 보내, 그 요청도 어딘가에서 기다리는 것을 본 뒤 풀어 준다. 그 요청의 응답 */
    private <T> String writeWhileDeletionWaits(String pausedAt, String what, Supplier<Future<T>> deletion, T expected) throws Exception {
        Browser passedLoginCheck = new Browser(web(), "203.0.113.54").withCsrf();
        AtomicReference<Future<T>> deleted = new AtomicReference<>();
        AtomicReference<Future<String>> added = new AtomicReference<>();

        transaction.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT user_id FROM " + pausedAt + " WHERE user_id = ? FOR UPDATE", member);
            locks.tables();
            deleted.set(deletion.get());
            locks.await(deleted.get(), pausedAt);
            added.set(executor.submit(() -> write(passedLoginCheck, what, member)));
            locks.await(added.get(), waiting -> waiting.size() == 2, pausedAt + "와 다른 한 곳");
        });

        assertThat(await(deleted.get())).as("삭제").isEqualTo(expected);
        return await(added.get());
    }

    private LocalDateTime dormantFor4Years() {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        jdbc.update("INSERT INTO dormant_profiles (user_id, email, name, moved_at) VALUES (?, ?, '회원', ?)", member, EMAIL, now.minusYears(4));
        jdbc.update("UPDATE users SET email = NULL, name = NULL, status = 'DORMANT', dormant_at = ? WHERE user_id = ?", now.minusYears(4), member);
        return now;
    }

    private String addWeekTodo(Browser browser, Long userId) {
        return write(browser, "주간 Todo", userId);
    }

    /** {@code userId}가 있으면 로그인 확인을 지난 것으로, 없으면 그 브라우저의 로그인으로 */
    private String write(Browser browser, String what, Long userId) {
        MockHttpServletRequestBuilder request = switch (what) {
            case "주간 Todo" -> post(TODOS).content(WEEK_TODO);
            case "일정" -> post("/api/v1/schedules").content("{\"title\":\"일정\",\"allDay\":false,\"start\":\"2026-09-25T10:00:00\",\"end\":\"2026-09-25T11:00:00\"}");
            case "일기" -> put("/api/v1/diaries/" + TODAY).content("{\"content\":\"일기\"}");
            case "메모" -> post("/api/v1/memos").content("{\"title\":\"메모\",\"content\":\"내용\"}");
            case "D-Day" -> post("/api/v1/ddays").content("{\"title\":\"디데이\",\"targetDate\":\"2026-10-01\"}");
            case "카테고리" -> post("/api/v1/categories").content("{\"name\":\"공부\"}");
            case "Todo 수정" -> patch(TODOS + "/" + ids.get("Todo 1")).content("{\"title\":\"바꿈\"}");
            case "Todo 카테고리 바꿈" -> patch(TODOS + "/" + ids.get("Todo 1")).content("{\"categoryId\":" + ids.get("카테고리 운동") + "}");
            case "Todo 삭제" -> delete(TODOS + "/" + ids.get("Todo 1"));
            case "Todo 순서 이동" -> put(TODOS + "/" + ids.get("Todo 1") + "/position").content("{\"afterId\":" + ids.get("Todo 2") + "}");
            case "일정 수정" -> patch("/api/v1/schedules/" + ids.get("일정")).content("{\"title\":\"바꿈\"}");
            case "일정 삭제" -> delete("/api/v1/schedules/" + ids.get("일정"));
            case "일기 덮어쓰기" -> put("/api/v1/diaries/" + TODAY).content("{\"content\":\"바꿈\"}");
            case "일기 삭제" -> delete("/api/v1/diaries/" + TODAY);
            case "메모 수정" -> patch("/api/v1/memos/" + ids.get("메모")).content("{\"title\":\"바꿈\"}");
            case "메모 삭제" -> delete("/api/v1/memos/" + ids.get("메모"));
            case "D-Day 수정" -> patch("/api/v1/ddays/" + ids.get("D-Day 1")).content("{\"title\":\"바꿈\"}");
            case "D-Day 삭제" -> delete("/api/v1/ddays/" + ids.get("D-Day 1"));
            case "D-Day 순서 이동" -> put("/api/v1/ddays/" + ids.get("D-Day 1") + "/position").content("{\"afterId\":" + ids.get("D-Day 2") + "}");
            case "카테고리 수정" -> patch("/api/v1/categories/" + ids.get("카테고리 공부")).content("{\"name\":\"바꿈\"}");
            case "카테고리 삭제" -> delete("/api/v1/categories/" + ids.get("카테고리 공부"));
            case "카테고리 순서 이동" -> put("/api/v1/categories/" + ids.get("카테고리 공부") + "/position").content("{\"afterId\":" + ids.get("카테고리 운동") + "}");
            default -> throw new IllegalArgumentException(what);
        };
        try {
            request.contentType(MediaType.APPLICATION_JSON);
            return result(browser.perform(userId == null ? request : request.with(as(userId))).andReturn().getResponse());
        } catch (Exception e) {
            throw new AssertionError(what + " 요청 실패", e);
        }
    }

    // ------------------------------------------------------------------ 겹친 요청이 끝난 뒤의 로그인 세션

    @Test
    @DisplayName("다른 기기의 저장이 탈퇴와 겹침: 기기 목록은 비고 그 기기는 401, 세션 본문도 Redis에 남지 않는다")
    void otherDeviceSession() throws Exception {
        String overlapped = sessionKey(otherDevice);
        String notOverlapped = sessionKey(leaving);
        overlapSaveWithWithdrawal(otherDevice);

        assertRowsGone();
        assertNoDevices();
        assertThat(redis.hasKey(notOverlapped)).as("겹치지 않은 세션 본문").isFalse();
        assertThat(access(otherDevice)).isEqualTo(ALL_401);
        assertThat(redis.hasKey(overlapped)).as("겹친 세션 본문").isFalse();
    }

    @Test
    @DisplayName("탈퇴한 브라우저의 다른 탭(같은 쿠키)의 저장이 겹침: 기기 목록은 비고 그 쿠키는 401, 세션 본문도 Redis에 남지 않는다")
    void sameCookieSession() throws Exception {
        Browser tab = new Browser(web(), leaving.ip);
        tab.sid = leaving.sid;
        tab.xsrf = leaving.xsrf;
        String overlapped = sessionKey(tab);
        overlapSaveWithWithdrawal(tab);

        assertMemberGone();
        assertNoDevices();
        assertThat(access(tab)).isEqualTo(ALL_401);
        assertThat(redis.hasKey(overlapped)).as("겹친 세션 본문").isFalse();
    }

    @Test
    @DisplayName("로그인 17일째 기기의 저장이 탈퇴와 겹침: 기기 목록은 비고 그 기기는 바로 401, 세션 본문도 Redis에 남지 않는다")
    void oldDeviceSession() throws Exception {
        clock.advance(Duration.ofDays(17)); // 16일이 지나면 요청마다 세션의 미사용 만료를 다시 쓴다 (SessionLifetimeFilter)
        leaving.postJson(ME + "/reauth", "{\"password\":\"" + PW + "\"}").andExpect(status().isNoContent());
        String overlapped = sessionKey(otherDevice);
        overlapSaveWithWithdrawal(otherDevice);

        assertRowsGone();
        assertNoDevices();
        assertThat(access(otherDevice)).isEqualTo(ALL_401);
        assertThat(redis.hasKey(overlapped)).as("겹친 세션 본문").isFalse();
    }

    private static final Map<String, String> ALL_401 = Map.of(
        ME, "401 UNAUTHENTICATED", ME + "/sessions", "401 UNAUTHENTICATED", SETTINGS, "401 UNAUTHENTICATED",
        TODOS + "?date=" + TODAY, "401 UNAUTHENTICATED", "POST " + TODOS, "401 UNAUTHENTICATED");

    /** 그 기기의 쿠키로 보낸 요청들의 응답 */
    private Map<String, String> access(Browser device) throws Exception {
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
            locks.tables();
            assertThat(settingsService.update(member, json.readTree(body)).darkMode()).isTrue();
            Future<Integer> sent = withdraw();
            locks.await(sent, table);
            return sent;
        });

        assertThat(await(withdrawal)).as("탈퇴").isEqualTo(204);
        assertMemberGone();
    }

    /** 저장이 설정 행을 잠근 직후 {@code deletion}을 보내고, 저장이 사이드바까지 바꾼 뒤 커밋한다. 한쪽이 취소되면 예외로 실패한다 */
    private <T> void assertBothSucceed(Supplier<Future<T>> deletion, T expected) throws Exception {
        Future<T> deleted = transaction.execute(status -> {
            jdbc.queryForList("SELECT user_id FROM user_settings WHERE user_id = ? FOR UPDATE", member);
            locks.tables();
            Future<T> sent = deletion.get();
            locks.await(sent, "user_settings");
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
            locks.tables();
            save.set(executor.submit(() -> device.perform(patch(SETTINGS).contentType(MediaType.APPLICATION_JSON).content(DARK_AND_SIDEBAR))
                .andReturn().getResponse().getStatus()));
            locks.await(save.get(), "sidebar_items");
            withdrawal.set(withdraw());
            locks.await(withdrawal.get(), "sidebar_items", "user_settings"); // 탈퇴는 사이드바를 잠그지 않은 채 설정을 기다린다
        });

        assertThat(await(save.get())).as("저장").isEqualTo(200);
        assertThat(await(withdrawal.get())).as("탈퇴").isEqualTo(204);
    }

    private void assertMemberGone() throws Exception {
        assertRowsGone();
        otherDevice.get(SETTINGS).andExpect(status().isUnauthorized());
    }

    private void assertRowsGone() {
        for (String table : List.of("users", "todos", "calendars", "ddays", "diaries", "memos", "user_settings", "sidebar_items", "categories", "password_credentials")) {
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
