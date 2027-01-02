package com.awesomedesk.j_planner.api.v1.me;

import java.util.List;

/** {@code GET /me} = 내 정보 + 확인표 (08 13-9). 확인표를 주는 곳은 여기 하나 */
public record MyAccountResponse(String email, String name, boolean hasPassword, List<LoginMethod> loginMethods, String accountTicket) {

    static MyAccountResponse of(MeResponse me, String accountTicket) {
        return new MyAccountResponse(me.email(), me.name(), me.hasPassword(), me.loginMethods(), accountTicket);
    }

    /** 스프링이 응답을 로그(DEBUG)에 적을 때 이메일·확인표가 남지 않게 */
    @Override
    public String toString() {
        return "MyAccountResponse";
    }
}
