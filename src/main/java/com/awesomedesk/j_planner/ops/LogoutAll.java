package com.awesomedesk.j_planner.ops;

import java.io.PrintStream;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 모든 회원 로그아웃 (#499) — 아직 아무것도 하지 않는다 */
public record LogoutAll(StringRedisTemplate redis, String target, PrintStream out) {

    public int run(String confirm) {
        return -1;
    }
}
