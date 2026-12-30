package com.awesomedesk.j_planner.common.log;

/** 로그에만 쓰는 예외 사본 — 메시지 대신 {@link ErrorSummary} 요약, 스택은 원래 것. 던지지 않는다 ({@link ErrorSummary#safe}) */
final class LoggedError extends RuntimeException {

    LoggedError(String summary, StackTraceElement[] stack, LoggedError cause) {
        super(summary, cause, false, true);
        setStackTrace(stack);
    }

    /** 스택은 원래 예외 것을 쓰므로 새로 채우지 않는다 */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
