package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;

/** 겹친 설정 PATCH가 서로의 변경을 지우지 않는다 — 실제 MySQL 잠금 (D-149, #453). DB 없는 확인은 {@code SettingsConcurrentUpdateTest} */
@DisplayName("US-26 설정 동시 변경 (D-149)")
class SettingsConcurrentUpdateAcceptanceTest extends AcceptanceTest {

    private static final String URL = "/api/v1/settings";

    @Autowired
    private TransactionTemplate transaction;

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    @Test
    @DisplayName("겹침(실제 잠금 대기): 주차 숨김과 작은 체크칸 숨김·월요일 시작·사이드바 순서를 함께 바꿔도 모두 남는다")
    void differentFields() throws Exception {
        List<Future<Integer>> calls = whileSettingsLocked(
            "{\"showWeekNumbers\":false}",
            "{\"weekStartDay\":\"MON\"}",
            "{\"showSmallTodoCheckboxes\":false}",
            "{\"sidebarItems\":[{\"type\":\"MEMO\",\"visible\":false},{\"type\":\"TODO\",\"visible\":true},{\"type\":\"DDAY\",\"visible\":true},{\"type\":\"DIARY\",\"visible\":true}]}");

        for (Future<Integer> call : calls) {
            assertThat(call.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        }
        getJson(URL)
            .andExpect(jsonPath("$.showWeekNumbers").value(false))
            .andExpect(jsonPath("$.weekStartDay").value("MON"))
            .andExpect(jsonPath("$.showSmallTodoCheckboxes").value(false))
            .andExpect(jsonPath("$.sidebarItems[0].type").value("MEMO"))
            .andExpect(jsonPath("$.sidebarItems[0].visible").value(false))
            .andExpect(jsonPath("$.sidebarItems.length()").value(4));
    }

    @Test
    @DisplayName("한 회원의 설정 저장을 기다리는 동안에도 읽기와 다른 회원의 저장은 바로 된다")
    void othersDoNotWait() {
        long other = createUser("other@test.local");
        transaction.executeWithoutResult(status -> {
            lock();
            assertDone(executor.submit(() -> mvc.perform(get(URL)).andReturn().getResponse().getStatus()));
            assertDone(executor.submit(() -> mvc.perform(patch(URL).with(as(other)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"showWeekNumbers\":false}")).andReturn().getResponse().getStatus()));
        });
    }

    /** 설정 행을 잠근 채 요청들을 보내 모두 기다리게 한 뒤 잠금을 푼다 */
    private List<Future<Integer>> whileSettingsLocked(String... patches) {
        return transaction.execute(status -> {
            lock();
            List<Future<Integer>> calls = java.util.Arrays.stream(patches)
                .map(json -> executor.submit(() -> patchJson(URL, json).andReturn().getResponse().getStatus())).toList();
            calls.forEach(call -> assertThatThrownBy(() -> call.get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class));
            return calls;
        });
    }

    private void lock() {
        jdbc.queryForList("SELECT user_id FROM user_settings WHERE user_id = ? FOR UPDATE", ADMIN_ID);
    }

    private static void assertDone(Future<Integer> call) {
        try {
            assertThat(call.get(5, TimeUnit.SECONDS)).isEqualTo(200);
        } catch (Exception e) {
            throw new AssertionError("잠금을 기다리면 안 되는 요청", e);
        }
    }
}
