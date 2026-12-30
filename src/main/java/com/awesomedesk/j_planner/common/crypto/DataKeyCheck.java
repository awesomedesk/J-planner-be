package com.awesomedesk.j_planner.common.crypto;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 틀린 암호화 키로 켜지는지 확인 (#499) — 아직 아무것도 하지 않는다 */
@Component
@RequiredArgsConstructor
public class DataKeyCheck implements InitializingBean {

    private final JdbcTemplate jdbc;
    private final DataCipher cipher;

    @Override
    public void afterPropertiesSet() {
    }
}
