package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 설정 저장이 끝나기 전에 조회한 값(V1)과 끝난 뒤 새로 조회한 값(V2) — 실제 MySQL (D-149, #453 가·나·다, 결과는 #463으로).
 * 겹친 PATCH의 보존과 조회가 기다리지 않는지는 {@link SettingsConcurrentUpdateAcceptanceTest}.
 * <p>
 * 순서는 시간으로 짐작하지 않는다. PATCH가 이 테스트의 잠금을 기다리는 것을 MySQL의 잠금 대기 기록에서 본 뒤 조회하고,
 * 조회가 끝난 뒤에도 그대로 기다리는지 다시 본다.
 * 이 기록은 performance_schema의 SELECT와 PROCESS 권한이 있어야 보인다. 격리 환경(qa-env.sh test)은 root라 되고,
 * 권한이 없는 로컬 계정에서는 순서를 증명할 수 없으므로 통과가 아니라 '건너뜀'이 된다.
 */
@DisplayName("US-26 설정 저장 중 조회 (D-149)")
class SettingsReadDuringSaveAcceptanceTest extends AcceptanceTest {

    private static final String URL = "/api/v1/settings";
    private static final String HIDE_WEEK_NUMBERS = "{\"showWeekNumbers\":false}";
    private static final String HIDE_WEEK_NUMBERS_AND_MOVE_MEMO = """
        {"showWeekNumbers":false,"sidebarItems":[{"type":"MEMO","visible":false},{"type":"TODO","visible":true},
         {"type":"DDAY","visible":true},{"type":"DIARY","visible":true}]}
        """;

    private static final List<String> OLD_ITEMS = List.of("TODO:true", "DDAY:true", "DIARY:true", "MEMO:true");
    private static final List<String> NEW_ITEMS = List.of("MEMO:false", "TODO:true", "DDAY:true", "DIARY:true");

    @Autowired
    private TransactionTemplate transaction;

    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    /** 실패해도 잠금은 이미 풀렸다(트랜잭션 안의 예외 → 롤백). 남은 PATCH가 다음 테스트의 데이터를 바꾸지 않게 끝까지 기다린다 */
    @AfterEach
    void waitForRemainingRequests() throws InterruptedException {
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).as("남은 요청이 끝남").isTrue();
    }

    @Test
    @DisplayName("가. 저장이 먼저: PATCH 200 뒤의 조회는 V1부터 새 값이다")
    void savedBeforeRead() throws Exception {
        assertThat(settings()).isEqualTo(new Seen(true, OLD_ITEMS));

        assertThat(await(send(HIDE_WEEK_NUMBERS_AND_MOVE_MEMO))).isEqualTo(200);

        assertThat(await(executor.submit(this::settings))).as("V1").isEqualTo(new Seen(false, NEW_ITEMS));
        assertThat(settings()).as("V2").isEqualTo(new Seen(false, NEW_ITEMS));
    }

    @Test
    @DisplayName("나. 조회가 먼저(PATCH가 설정 행 잠금을 기다림): V1은 옛 값, 저장이 끝난 뒤 V2는 새 값")
    void readWhileWaitingForLock() throws Exception {
        // 아직 아무것도 쓰지 않았다
        Observed observed = readWhilePatchWaits("user_settings", false, HIDE_WEEK_NUMBERS);

        assertThat(observed.v1()).as("V1").isEqualTo(new Seen(true, OLD_ITEMS));
        assertThat(await(observed.patch())).as("PATCH 결과").isEqualTo(200);
        assertThat(settings()).as("V2").isEqualTo(new Seen(false, OLD_ITEMS));
    }

    @Test
    @DisplayName("다. 조회가 먼저(PATCH가 설정을 썼지만 커밋 전): V1은 둘 다 옛 값, 저장이 끝난 뒤 V2는 둘 다 새 값")
    void readBeforeCommit() throws Exception {
        // 설정 행을 쓴 뒤 사이드바를 지우려다 기다린다
        Observed observed = readWhilePatchWaits("sidebar_items", true, HIDE_WEEK_NUMBERS_AND_MOVE_MEMO);

        assertThat(observed.v1()).as("V1").isEqualTo(new Seen(true, OLD_ITEMS));
        assertThat(await(observed.patch())).as("PATCH 결과").isEqualTo(200);
        assertThat(settings()).as("V2").isEqualTo(new Seen(false, NEW_ITEMS));
    }

    // ------------------------------------------------------------------ 순서 만들기

    /** 회원의 {@code table} 행을 잠근 채 PATCH를 보내, 그 잠금을 기다리는 동안 조회한다. 돌아올 때는 잠금이 풀려 있다 */
    private Observed readWhilePatchWaits(String table, boolean wrote, String json) {
        return transaction.execute(status -> {
            jdbc.queryForList("SELECT user_id FROM " + table + " WHERE user_id = ? FOR UPDATE", ADMIN_ID);
            waiting(); // 권한이 없으면 PATCH를 보내기 전에 건너뛴다

            Future<Integer> patch = send(json);
            Waiting expected = new Waiting(table, wrote);
            awaitWaiting(expected, patch);

            // 다른 스레드 = 다른 연결. 이 스레드에서 조회하면 잠근 트랜잭션에 들어간다
            Seen v1 = await(executor.submit(this::settings));

            assertThat(patch.isDone()).as("조회가 끝났을 때 PATCH는 진행 중").isFalse();
            assertThat(waiting()).as("조회가 끝난 뒤에도 같은 잠금을 기다림").containsExactly(expected);
            return new Observed(v1, patch);
        });
    }

    private void awaitWaiting(Waiting expected, Future<Integer> patch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        List<Waiting> last = waiting();
        while (!last.equals(List.of(expected))) {
            assertThat(patch.isDone()).as("PATCH가 잠금을 기다리지 않고 끝남").isFalse();
            assertThat(System.nanoTime()).as("10초 안에 %s 대기를 보지 못함. 마지막 기록: %s", expected, last).isLessThan(deadline);
            pause();
            last = waiting();
        }
    }

    /** 이 연결의 잠금을 기다리는 트랜잭션: 기다리는 테이블과, 그 전에 이미 쓴 행이 있는지 */
    private List<Waiting> waiting() {
        try {
            return jdbc.query("""
                SELECT l.OBJECT_NAME AS waiting_table, t.trx_rows_modified AS rows_written
                  FROM performance_schema.data_lock_waits w
                  JOIN performance_schema.data_locks l
                    ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                  JOIN information_schema.INNODB_TRX t ON t.trx_id = w.REQUESTING_ENGINE_TRANSACTION_ID
                 WHERE w.BLOCKING_THREAD_ID = PS_CURRENT_THREAD_ID()
                 GROUP BY w.REQUESTING_ENGINE_TRANSACTION_ID, l.OBJECT_NAME, t.trx_rows_modified
                """, (rs, i) -> new Waiting(rs.getString("waiting_table"), rs.getLong("rows_written") > 0));
        } catch (DataAccessException e) {
            Assumptions.assumeFalse(isPermissionDenied(e), "잠금 대기 기록을 볼 권한이 없어 순서를 확인할 수 없음 — qa-env.sh test에서 실행");
            throw e;
        }
    }

    /** 1142 = 테이블 권한 없음, 1227 = PROCESS 권한 없음 */
    private static boolean isPermissionDenied(DataAccessException e) {
        return NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql
            && (sql.getErrorCode() == 1142 || sql.getErrorCode() == 1227);
    }

    /** INNODB_TRX는 0.1초보다 자주 읽으면 예전 내용을 그대로 준다 */
    private static void pause() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("기다리다 중단됨", e);
        }
    }

    // ------------------------------------------------------------------ 요청

    private Future<Integer> send(String json) {
        Callable<Integer> patch = () -> patchJson(URL, json).andReturn().getResponse().getStatus();
        return executor.submit(patch);
    }

    private Seen settings() throws Exception {
        ResultActions result = getJson(URL);
        assertThat(result.andReturn().getResponse().getStatus()).isEqualTo(200);
        List<Map<String, Object>> items = read(result, "$.sidebarItems");
        return new Seen(read(result, "$.showWeekNumbers"),
            items.stream().map(item -> item.get("type") + ":" + item.get("visible")).toList());
    }

    private static <T> T await(Future<T> call) {
        try {
            return call.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("요청이 끝나지 않았거나 실패함", e);
        }
    }

    /** 조회한 값: 주차 표시와 사이드바 항목(순서대로 '항목:표시') */
    private record Seen(boolean showWeekNumbers, List<String> sidebarItems) {
    }

    private record Observed(Seen v1, Future<Integer> patch) {
    }

    private record Waiting(String table, boolean wrote) {
    }
}
