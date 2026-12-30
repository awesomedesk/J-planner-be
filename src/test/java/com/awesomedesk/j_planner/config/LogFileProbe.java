package com.awesomedesk.j_planner.config;

import ch.qos.logback.classic.LoggerContext;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;

/**
 * {@link LogFileRetentionTest}가 따로 띄우는 작은 프로그램 (#493). 실제 application.yml·logback-spring.xml로 로그만 켜고
 * 파일 로그에 한 줄을 남긴 뒤 끝난다. DB·Redis·웹 서버는 켜지 않는다. 로그는 작업 폴더의 ./logs에 쌓인다.
 */
public class LogFileProbe {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(LogFileSettings.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.run().close();
        LoggerFactory.getLogger("org.springframework.web.LogFileProbe").error(System.getProperty("probe.line"));
        // 비동기로 도는 옛 파일 정리가 끝날 때까지 기다린다
        ((LoggerContext) LoggerFactory.getILoggerFactory()).stop();
    }
}
