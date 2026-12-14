package com.spring.aichat.domain.chat;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * [docs/73] 가정 메타 리포지토리. JPA 스캔 범위({@code com.spring.aichat} — Boot 기본) 안의
 * {@code domain.chat}에 둔다(ChatRoomRepository와 같은 패키지 — Mongo 스캔 패키지와 겹치지만 Spring Data
 * 다중 저장소 엄격 모드가 JpaRepository를 JPA로만 배정한다. 같은 패키지의 기존 JPA 리포지토리가 그 선례다).
 */
public interface StorySimulationRepository extends JpaRepository<StorySimulation, Long> {

    List<StorySimulation> findByParentRoomIdOrderByCreatedAtDesc(Long parentRoomId);

    List<StorySimulation> findByParentRoomIdAndStatusIn(Long parentRoomId, Collection<String> statuses);

    Optional<StorySimulation> findFirstBySimRoomIdOrderByIdDesc(Long simRoomId);

    long countByParentRoomId(Long parentRoomId);

    /** 하루 1회 — 남기는 시점의 본편 날짜(canon_day)로 센다. */
    long countByParentRoomIdAndStatusAndCanonDay(Long parentRoomId, String status, Integer canonDay);

    /** 유저별 하루 시작 상한. */
    long countByUserIdAndCreatedAtGreaterThanEqual(Long userId, java.time.LocalDateTime since);

    /** 로그 편입이 끝나지 않은 '있었던 일로' — 조회 때 재시도. */
    List<StorySimulation> findByParentRoomIdAndStatusAndCanonLogsAppendedFalse(Long parentRoomId, String status);

    /** 턴 TX-2·남기기에서 같은 행을 두 요청이 동시에 고치지 않게. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM StorySimulation s WHERE s.id = :id")
    Optional<StorySimulation> findByIdForUpdate(@Param("id") Long id);

    void deleteByParentRoomId(Long parentRoomId);
}
