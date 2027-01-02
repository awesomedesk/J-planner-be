package com.awesomedesk.j_planner.api.v1.me;

/** 구글로 이동하기 직전의 확인 {@code POST /me/google/start} (08 13-9). purpose = CONNECT / REAUTH */
public record GoogleStartRequest(String purpose) {
}
