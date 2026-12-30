package com.awesomedesk.j_planner.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 모든 회원 로그아웃 명령 logout-all (#499). Redis 없이 — 메모리의 가짜 키 목록 */
class LogoutAllTest {

    private static final String TARGET = "redis.example.com:6379/0";
    private static final List<String> SESSION_KEYS = List.of(
        "jp:session:sessions:synthetic-1", "jp:session:sessions:expires:synthetic-1", "jp:session:sessions:synthetic-2",
        "jp:session:expirations:1790000000000", "jp:session:index:org.springframework.session.FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME:7");
    private static final List<String> OTHER_KEYS = List.of(
        "jp:rl:login-account:abc", "jp:rl:login-ip:def", "jpadm:session:sessions:operator", "jp:sessions-other");

    private final Set<String> keys = new TreeSet<>();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

    @BeforeEach
    void setUp() {
        keys.addAll(SESSION_KEYS);
        keys.addAll(OTHER_KEYS);
        when(redis.scan(any(ScanOptions.class))).thenAnswer(call -> cursor(call.<ScanOptions>getArgument(0).getPattern()));
        when(redis.delete(anyCollection())).thenAnswer(call -> {
            Collection<String> given = call.getArgument(0);
            long before = keys.size();
            keys.removeAll(given);
            return before - keys.size();
        });
    }

    @Test
    @DisplayName("확인 값이 없거나 다르면 아무것도 지우지 않고, 대상·세션 수·적어야 할 확인 값만 보여 준다")
    void notConfirmed() {
        for (String confirm : new String[] {null, "", "yes", "redis.example.com:6379/1", "localhost:6379/0"}) {
            bytes.reset();
            assertThat(run(confirm)).isEqualTo(2);
            assertThat(keys).hasSize(SESSION_KEYS.size() + OTHER_KEYS.size());
            assertThat(printed()).contains("--confirm=" + TARGET, "세션 2개", "지우지 않았습니다");
        }
    }

    @Test
    @DisplayName("확인 값이 맞으면 서비스 세션 키만 모두 지운다 — 로그인 실패 횟수(jp:rl)와 어드민 세션은 남긴다")
    void deletesOnlySessions() {
        assertThat(run(TARGET)).isZero();
        assertThat(keys).containsExactlyInAnyOrderElementsOf(OTHER_KEYS);
        assertThat(printed()).contains("세션 2개").doesNotContain("synthetic-1"); // 세션 ID는 출력하지 않는다
    }

    @Test
    @DisplayName("세션이 많아도(나눠 지움) 모두 지우고, 하나도 없어도 성공이다")
    void manyAndNone() {
        for (int i = 0; i < 1234; i++) {
            keys.add("jp:session:sessions:many-" + i);
        }
        assertThat(run(TARGET)).isZero();
        assertThat(keys).containsExactlyInAnyOrderElementsOf(OTHER_KEYS);
        assertThat(run(TARGET)).isZero();
    }

    @Test
    @DisplayName("지운 뒤 다시 세어 남은 세션이 있으면(BE가 켜져 있음) 실패로 끝난다")
    void sessionsComeBack() {
        doAnswer(call -> {
            keys.removeAll(call.<Collection<String>>getArgument(0));
            keys.add("jp:session:sessions:came-back");
            return 1L;
        }).when(redis).delete(anyCollection());
        assertThat(run(TARGET)).isEqualTo(1);
        assertThat(printed()).contains("BE");
    }

    @Test
    @DisplayName("Redis에 닿지 못하면 실패로 끝난다 — 오류 메시지 원문은 출력하지 않는다")
    void redisDown() {
        when(redis.scan(any(ScanOptions.class))).thenThrow(new RedisConnectionFailureException("synthetic-secret-in-message"));
        assertThat(run(TARGET)).isEqualTo(1);
        assertThat(printed()).contains("RedisConnectionFailureException").doesNotContain("synthetic-secret-in-message");
    }

    @Test
    @DisplayName("logout-all 이라고 적었을 때만 명령으로 실행하고, 그 밖에는 평소처럼 서버를 켠다")
    void requested() {
        assertThat(LogoutAllCommand.requested(new String[] {"logout-all"})).isTrue();
        assertThat(LogoutAllCommand.requested(new String[] {"--spring.profiles.active=prd", "logout-all", "--confirm=x"})).isTrue();
        assertThat(LogoutAllCommand.requested(new String[] {})).isFalse();
        assertThat(LogoutAllCommand.requested(new String[] {"--logout-all", "--confirm=x"})).isFalse();
    }

    @Test
    @DisplayName("명령은 DB·웹 서버 없이 Redis 설정만으로 뜬다 — 닿지 않는 Redis면 실패(1)")
    void startsWithoutDatabase() {
        int code = LogoutAllCommand.run(new String[] {"logout-all", "--confirm=127.0.0.1:1/3",
            "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=1", "--spring.data.redis.database=3"}, out);
        assertThat(code).isEqualTo(1);
        assertThat(printed()).contains("127.0.0.1:1/3");
    }

    private int run(String confirm) {
        return new LogoutAll(redis, TARGET, out).run(confirm);
    }

    private String printed() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    private Cursor<String> cursor(String pattern) {
        assertThat(pattern).endsWith("*");
        Iterator<String> found = keys.stream().filter(k -> k.startsWith(pattern.substring(0, pattern.length() - 1))).toList().iterator();
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenAnswer(call -> found.hasNext());
        when(cursor.next()).thenAnswer(call -> found.next());
        return cursor;
    }
}
