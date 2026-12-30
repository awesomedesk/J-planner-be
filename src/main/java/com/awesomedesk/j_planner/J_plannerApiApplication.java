package com.awesomedesk.j_planner;

import com.awesomedesk.j_planner.common.aop.logger.LoggerAspect;
import com.awesomedesk.j_planner.ops.LogoutAllCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Configuration
@Import(LoggerAspect.class)
public class J_plannerApiApplication {
    public static void main(String[] args) {
        if (LogoutAllCommand.requested(args)) { // 모든 회원 로그아웃 (#499) — 서버를 켜지 않고 끝난다
            System.exit(LogoutAllCommand.run(args, System.out));
        }
        SpringApplication.run(J_plannerApiApplication.class, args);
    }
}
