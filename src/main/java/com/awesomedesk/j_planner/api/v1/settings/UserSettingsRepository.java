package com.awesomedesk.j_planner.api.v1.settings;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface UserSettingsRepository extends JpaRepository<UserSettings, Long> {

    /** 바꾸기 전에 읽는다: 트랜잭션이 끝날 때까지 이 회원의 설정 행을 잠그고 최신 값을 준다 (D-149) */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<UserSettings> findWithLockByUserId(Long userId);
}
