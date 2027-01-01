package com.awesomedesk.j_planner.api.v1.settings;

import static com.awesomedesk.j_planner.support.ApiExceptionAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awesomedesk.j_planner.common.api.JsonMergePatch;
import com.awesomedesk.j_planner.common.api.RequestValidator;
import jakarta.persistence.LockModeType;
import jakarta.validation.Validation;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.data.jpa.repository.Lock;
import tools.jackson.databind.json.JsonMapper;

/**
 * 같은 회원의 설정 PATCH가 겹쳐도 다른 항목의 변경을 잃지 않는다 (D-149, #453).
 * DB 없이: 회원의 설정 행 하나를 흉내 낸 {@link FakeRow}로, 첫 요청이 저장을 확정하기 전에 둘째 요청을 끼워 넣는다.
 * 실제 MySQL의 잠금은 {@code SettingsConcurrentUpdateAcceptanceTest}가 확인한다.
 */
class SettingsConcurrentUpdateTest {

    private static final long USER = 7;
    private static final List<SettingsResponse.SidebarItem> SIDEBAR =
        Arrays.stream(SidebarItemType.values()).map(type -> new SettingsResponse.SidebarItem(type, true)).toList();

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final FakeRow row = new FakeRow();
    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    @Test
    @DisplayName("겹친 요청, 다른 항목: 주차 숨김과 월요일 시작이 둘 다 남는다")
    void differentFields() throws Exception {
        overlap("{\"showWeekNumbers\":false}", "{\"weekStartDay\":\"MON\"}");

        assertThat(row.saved.showWeekNumbers()).isFalse();
        assertThat(row.saved.weekStartDay()).isEqualTo(WeekStartDay.MON);
        assertThat(row.saved.colorTheme()).isEqualTo(ColorTheme.GRAY); // 보내지 않은 항목은 그대로
    }

    @Test
    @DisplayName("D-154 겹친 요청: 작은 Todo 체크칸 숨김과 월요일 시작이 순서와 상관없이 둘 다 남는다")
    void smallTodoCheckboxes() throws Exception {
        overlap("{\"showSmallTodoCheckboxes\":false}", "{\"weekStartDay\":\"MON\"}");
        assertThat(smallTodoCheckboxes(row.saved)).isEqualTo(false);
        assertThat(row.saved.weekStartDay()).isEqualTo(WeekStartDay.MON);

        overlap("{\"weekStartDay\":\"SUN\"}", "{\"showSmallTodoCheckboxes\":true}");
        assertThat(smallTodoCheckboxes(row.saved)).isEqualTo(true);
        assertThat(row.saved.weekStartDay()).isEqualTo(WeekStartDay.SUN);
    }

    @Test
    @DisplayName("D-154 작은 Todo 체크칸: true·false만 — null·문자열·숫자는 그 필드 오류이고 함께 보낸 항목도 저장하지 않는다")
    void smallTodoCheckboxesOnlyBoolean() {
        for (String wrong : List.of("null", "\"no\"", "\"false\"", "\"\"", "0", "1", "{}", "[]")) {
            assertFieldError(() -> patch("{\"weekStartDay\":\"MON\",\"showSmallTodoCheckboxes\":" + wrong + "}"), "showSmallTodoCheckboxes");
        }
        assertThat(row.saved.weekStartDay()).isEqualTo(WeekStartDay.SUN);
        assertThat(smallTodoCheckboxes(row.saved)).isEqualTo(true);
    }

    /** 설정을 JSON으로 바꿨을 때의 값. 항목이 없으면 null */
    private Object smallTodoCheckboxes(Object settings) {
        return mapper.convertValue(settings, Map.class).get("showSmallTodoCheckboxes");
    }

    @Test
    @DisplayName("겹친 요청, 같은 항목: 서버가 나중에 처리한 '표시'가 남는다 — 예전 값과 같다고 저장을 건너뛰지 않는다")
    void sameField() throws Exception {
        overlap("{\"showWeekNumbers\":false}", "{\"showWeekNumbers\":true}");

        assertThat(row.saved.showWeekNumbers()).isTrue();
    }

    @Test
    @DisplayName("값이 틀린 요청은 아무것도 저장하지 않고, 다음 요청은 그대로 된다")
    void invalidThenValid() {
        assertFieldError(() -> patch("{\"weekStartDay\":\"MON\",\"slotMinutes\":45}"), "slotMinutes");
        assertThat(row.saved.weekStartDay()).isEqualTo(WeekStartDay.SUN);

        SettingsResponse response = patch("{\"showWeekNumbers\":false}");

        assertThat(response.showWeekNumbers()).isFalse();
        assertThat(response.sidebarItems()).isEqualTo(SIDEBAR);
        assertThat(row.saved.showWeekNumbers()).isFalse();
    }

    @Test
    @DisplayName("읽기(GET)는 설정 행을 잠그지 않는다 — 저장 중에도 기다리지 않는다")
    void readDoesNotLock() {
        row.transaction(() -> service().get(USER));
        assertThat(row.lockedReads).isZero();
    }

    /** 첫 요청이 확정하기 직전에 둘째 요청을 시작한다. 둘째가 이미 읽었거나 잠금을 기다리면 첫 요청을 확정하고, 둘째를 끝낸다 */
    private void overlap(String first, String second) throws Exception {
        CountDownLatch firstDone = new CountDownLatch(1);
        CountDownLatch secondRead = new CountDownLatch(1);
        Future<?>[] running = new Future[1];
        Thread firstThread = Thread.currentThread();
        row.afterRead = () -> {
            if (Thread.currentThread() != firstThread) {
                secondRead.countDown();
            }
        };
        row.beforeCommit = () -> {
            if (Thread.currentThread() != firstThread) {
                await(firstDone); // 잠그지 않는 코드에서도 순서를 고정한다: 둘째가 나중에 확정
                return;
            }
            running[0] = executor.submit(() -> patch(second));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (secondRead.getCount() > 0 && !row.lock.hasQueuedThreads()) {
                assertThat(System.nanoTime()).as("둘째 요청이 읽거나 기다리기까지").isLessThan(until);
                Thread.onSpinWait();
            }
        };
        patch(first);
        firstDone.countDown();
        running[0].get(5, TimeUnit.SECONDS);
    }

    private SettingsResponse patch(String json) {
        return row.transaction(() -> service().update(USER, mapper.readTree(json)));
    }

    private SettingsService service() {
        SidebarItemStore sidebar = mock(SidebarItemStore.class);
        when(sidebar.find(anyLong())).thenReturn(SIDEBAR);
        return new SettingsService(mock(UserSettingsRepository.class, row::answer), sidebar, new JsonMergePatch(mapper),
            new RequestValidator(Validation.buildDefaultValidatorFactory().getValidator()));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 설정 행 하나. 트랜잭션마다 읽은 값을 엔티티로 주고, 확정할 때 바뀌었으면 <b>모든 열</b>을 쓴다 (Hibernate 기본 동작).
     * {@code @Lock(PESSIMISTIC_WRITE)} 메서드로 읽으면 확정·취소까지 행을 잠근다.
     */
    private static class FakeRow {

        final ReentrantLock lock = new ReentrantLock(true);
        final ThreadLocal<UserSettings> entity = new ThreadLocal<>();
        volatile SettingsRequest saved = JsonMapper.builder().build().readValue("""
            {"weekStartDay":"SUN","startView":"MONTH","timeFormat":"24H","slotMinutes":60,"showWeekNumbers":true,"showSmallTodoCheckboxes":true,
             "darkMode":false,"colorTheme":"GRAY","sidebarOpen":true,"sidebarItems":[]}
            """, SettingsRequest.class);
        volatile int lockedReads;
        Runnable afterRead = () -> { };
        Runnable beforeCommit = () -> { };

        <T> T transaction(java.util.function.Supplier<T> work) {
            try {
                T result = work.get();
                SettingsRequest read = loaded.get();
                beforeCommit.run();
                SettingsRequest now = values(entity.get());
                if (!now.equals(read)) {
                    saved = now;
                }
                return result;
            } finally {
                entity.remove();
                loaded.remove();
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        }

        private final ThreadLocal<SettingsRequest> loaded = new ThreadLocal<>();

        Object answer(InvocationOnMock call) {
            if (!Optional.class.equals(call.getMethod().getReturnType())) {
                return null; // flush
            }
            assertThat(call.<Long>getArgument(0)).isEqualTo(USER);
            Lock mode = call.getMethod().getAnnotation(Lock.class);
            if (mode != null && mode.value() == LockModeType.PESSIMISTIC_WRITE && !lock.isHeldByCurrentThread()) {
                assertThat(entity.get()).as("잠그기 전에 읽은 값이 없어야 한다").isNull();
                lock.lock();
                lockedReads++;
            }
            if (entity.get() == null) {
                UserSettings read = new UserSettings();
                read.apply(saved);
                loaded.set(saved);
                entity.set(read);
                afterRead.run();
            }
            return Optional.of(entity.get());
        }

        private static SettingsRequest values(UserSettings settings) {
            return SettingsResponse.of(settings, List.of()).toRequest();
        }
    }
}
