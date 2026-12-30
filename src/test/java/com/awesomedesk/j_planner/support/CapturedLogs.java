package com.awesomedesk.j_planner.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;

/** 시험하는 동안 모든 로그를 TRACE까지 모은다 — 메시지와 예외 스택(원인·suppressed 포함)을 함께 본다 */
public final class CapturedLogs implements AutoCloseable {

    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private final Level before = root.getLevel();
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();

    public CapturedLogs() {
        root.setLevel(Level.TRACE);
        events.start();
        root.addAppender(events);
    }

    public String all() {
        return text(List.copyOf(events.list));
    }

    /** 그 클래스가 남긴 그 수준의 기록 */
    public String of(Class<?> logger, Level level) {
        return text(List.copyOf(events.list).stream().filter(e -> e.getLoggerName().equals(logger.getName()) && e.getLevel() == level).toList());
    }

    /** 그 값이 들어 있는 기록을 "수준 로거" 로 (예외 스택 포함, 겹치면 한 번) */
    public List<String> whoLogged(String value) {
        return List.copyOf(events.list).stream().filter(e -> text(List.of(e)).contains(value))
            .map(e -> e.getLevel() + " " + e.getLoggerName()).distinct().toList();
    }

    private static String text(List<ILoggingEvent> list) {
        return list.stream()
            .map(e -> e.getFormattedMessage() + "\n" + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy())))
            .collect(Collectors.joining("\n"));
    }

    @Override
    public void close() {
        root.detachAppender(events);
        root.setLevel(before);
    }
}
