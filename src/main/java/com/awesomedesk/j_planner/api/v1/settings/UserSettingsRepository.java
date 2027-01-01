package com.awesomedesk.j_planner.api.v1.settings;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserSettingsRepository extends JpaRepository<UserSettings, Long> {

    /** 바꾸기 전에 읽는다: 트랜잭션이 끝날 때까지 이 회원의 설정 행을 잠그고 최신 값을 준다 (D-149) */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<UserSettings> findWithLockByUserId(Long userId);

    /** 회원 행이 있으면 1, 없으면 0 — 설정 행이 없는 까닭이 탈퇴인지 가린다 (#333) */
    @Query(value = "SELECT COUNT(*) FROM users WHERE user_id = :userId", nativeQuery = true)
    long countMembers(@Param("userId") Long userId);
}
