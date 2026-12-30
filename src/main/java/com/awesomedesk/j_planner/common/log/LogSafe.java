package com.awesomedesk.j_planner.common.log;

/** 로그에 적어도 되는 짧은 설명(코드·종류)을 스스로 내주는 예외. 입력값·개인정보를 넣지 않는다 (#333) */
public interface LogSafe {

    String logDetail();
}
