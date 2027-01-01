package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.Assumptions;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 요청이 정말 잠금을 기다리는지 MySQL의 잠금 대기 기록으로 확인한다 — 순서를 시간으로 짐작하지 않는다 (#333).
 * 기록을 볼 권한이 없으면 통과가 아니라 '건너뜀'이 된다 (qa-env.sh test는 root).
 */
final class LockWaits {

    private final JdbcTemplate jdbc;

    LockWaits(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code request}를 보낸 뒤, 기다리는 테이블이 정확히 {@code tables}가 될 때까지 (10초) */
    void await(Future<?> request, String... tables) {
        Set<String> expected = new TreeSet<>(List.of(tables));
        await(request, expected::equals, expected.toString());
    }

    void await(Future<?> request, Predicate<Set<String>> reached, String expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Set<String> last = tables();
        while (!reached.test(last)) {
            assertThat(request.isDone()).as("요청이 잠금을 기다리지 않고 끝남").isFalse();
            assertThat(System.nanoTime()).as("10초 안에 %s 대기를 보지 못함. 마지막 기록: %s", expected, last).isLessThan(deadline);
            pause();
            last = tables();
        }
    }

    /** 지금 잠금을 기다리는 요청들이 기다리는 테이블 (이 테스트 DB만). 요청을 보내기 전에 부르면 권한이 없을 때 거기서 건너뛴다 */
    Set<String> tables() {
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
}
