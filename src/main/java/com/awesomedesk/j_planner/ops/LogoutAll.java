package com.awesomedesk.j_planner.ops;

import com.awesomedesk.j_planner.common.log.ErrorSummary;
import com.awesomedesk.j_planner.config.SessionConfig;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 모든 회원 로그아웃 (#499) — 서비스 세션 키({@code jp:session:*})만 지운다. 요청 제한·로그인 실패 횟수({@code jp:rl:*})와 어드민 세션은 남긴다.
 * <b>BE를 모두 끈 뒤</b> 실행한다: 켜져 있으면 처리 중이던 요청이 지운 세션을 다시 저장할 수 있다 (순서는 README '모든 회원 로그아웃').
 *
 * @param target 지울 Redis "호스트:포트/DB번호" — 실제 연결에서 읽은 값. 똑같이 적어야만 지운다
 */
public record LogoutAll(StringRedisTemplate redis, String target, PrintStream out) {

    static final int DONE = 0;
    static final int FAILED = 1;
    static final int NOT_CONFIRMED = 2;

    private static final String KEYS = SessionConfig.NAMESPACE + ":";
    private static final String SESSIONS = KEYS + "sessions:";
    private static final String EXPIRES = SESSIONS + "expires:";
    private static final int BATCH = 500;

    /** @return 종료 코드: 0 모두 지움, 1 실패(남았을 수 있음), 2 확인 값이 없거나 달라 지우지 않음 */
    public int run(String confirm) {
        out.println("[logout-all] 대상 Redis: " + target);
        try {
            Set<String> keys = sessionKeys();
            out.println("[logout-all] 세션 " + sessions(keys) + "개 (키 " + keys.size() + "개)");
            if (!target.equals(confirm)) {
                out.println("[logout-all] 지우지 않았습니다. BE를 모두 끈 뒤, 대상이 맞으면 확인 값을 붙여 다시 실행하세요: --confirm=" + target);
                return NOT_CONFIRMED;
            }
            List<String> all = new ArrayList<>(keys);
            for (int from = 0; from < all.size(); from += BATCH) {
                redis.delete(all.subList(from, Math.min(from + BATCH, all.size())));
            }
            int left = sessionKeys().size();
            if (left > 0) {
                out.println("[logout-all] 실패: 지운 뒤에도 키 " + left + "개가 있습니다. BE가 모두 꺼졌는지 확인하고 다시 실행하세요");
                return FAILED;
            }
            out.println("[logout-all] 끝: 모든 회원을 로그아웃했습니다. 로그인 실패 횟수는 그대로입니다");
            return DONE;
        } catch (RuntimeException e) {
            out.println("[logout-all] 실패: " + ErrorSummary.of(e));
            out.println("[logout-all] 세션이 남아 있을 수 있습니다. Redis 접속 정보를 확인하고 다시 실행하세요");
            return FAILED;
        }
    }

    /** KEYS는 Redis를 멈춰 세우므로 SCAN. 같은 키가 두 번 나올 수 있어 Set */
    private Set<String> sessionKeys() {
        Set<String> keys = new HashSet<>();
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(KEYS + "*").count(1000).build())) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }

    private static long sessions(Set<String> keys) {
        return keys.stream().filter(key -> key.startsWith(SESSIONS) && !key.startsWith(EXPIRES)).count();
    }
}
