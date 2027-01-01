package com.awesomedesk.j_planner.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.awesomedesk.j_planner.ops.LogoutAll;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 모든 회원 로그아웃 명령을 실제 Redis 세션으로 (#499) */
@DisplayName("모든 회원 로그아웃 명령 logout-all")
class LogoutAllAcceptanceTest extends BrowserAcceptanceTest {

    private static final String ME = "/api/v1/me";
    private static final String PW = "member-password-123";

    @Test
    @DisplayName("모든 회원의 모든 기기가 로그아웃되고, 로그인 실패 횟수는 남고, 다시 로그인할 수 있다. 확인 값이 틀리면 그대로다")
    void logsEveryoneOut() throws Exception {
        setPassword(createUser("kim@test.local"), PW);
        setPassword(createUser("lee@test.local"), PW);
        Browser kim = loggedIn("kim@test.local", PW, "198.51.100.71");
        Browser lee = loggedIn("lee@test.local", PW, "198.51.100.72");
        browser("198.51.100.73").withCsrf().login("park@test.local", "wrong-password-000").andExpect(status().isUnauthorized());
        LogoutAll command = new LogoutAll(redis, "test:6379/1", new PrintStream(new ByteArrayOutputStream()));

        assertThat(command.run("test:6379/0")).isEqualTo(2);
        kim.get(ME).andExpect(status().isOk());

        // 명령 바로 앞에서 본다 — 위의 조회도 요청 제한 키를 만든다
        Set<String> limits = redis.keys("jp:rl:*");
        assertThat(limits).anyMatch(key -> key.startsWith("jp:rl:login-fail:"));
        assertThat(command.run("test:6379/1")).isZero();
        assertThat(redis.keys("jp:session:*")).isEmpty();
        assertThat(redis.keys("jp:rl:*")).isEqualTo(limits);
        kim.get(ME).andExpect(status().isUnauthorized());
        lee.get(ME).andExpect(status().isUnauthorized());
        loggedIn("kim@test.local", PW, "198.51.100.74").get(ME).andExpect(status().isOk());
    }
}
