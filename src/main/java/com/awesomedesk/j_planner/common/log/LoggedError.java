package com.awesomedesk.j_planner.common.log;

/** 메시지를 뺀 예외 사본 — 메시지 자리에 {@link ErrorSummary} 요약, 스택은 원래 것 ({@link ErrorSummary#safe}) */
final class LoggedError extends RuntimeException implements LogSafe {

    LoggedError(String summary, StackTraceElement[] stack, LoggedError cause) {
        super(summary, cause, false, true);
        setStackTrace(stack);
    }

    @Override
    public String logDetail() {
        return getMessage();
    }

    /** 스택은 원래 예외 것을 쓰므로 새로 채우지 않는다 */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
