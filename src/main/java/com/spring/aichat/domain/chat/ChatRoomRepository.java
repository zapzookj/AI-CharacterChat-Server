package com.spring.aichat.domain.chat;

import com.spring.aichat.domain.enums.ChatMode;
import com.spring.aichat.domain.enums.WorldId;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * ChatRoom Repository — V2 듀얼 모드 지원.
 *
 * <p>[V1 메서드 보존]
 * Sandbox 모드는 V1 호환을 유지하므로 character 기반 메서드들 모두 유지.
 *
 * <p>[V2 신규 메서드]
 * World 기반 조회/검증 메서드 추가. STORY 모드 전용.
 *
 * <p>[EntityGraph 정책]
 * V1 메서드들은 {@code "character"}만 fetch. V2 메서드들은 {@code "world"}만 fetch.
 * Continue 패널처럼 *두 모드 혼합 리스트*가 필요한 경우 별도 메서드 {@code findAllByUser_IdWithModes}로 둘 다 fetch.
 */
public interface ChatRoomRepository extends JpaRepository<ChatRoom, Long> {

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  공통 조회
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    Optional<ChatRoom> findById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ChatRoom r WHERE r.id = :id")
    Optional<ChatRoom> findByIdForUpdate(@Param("id") Long id);

    Optional<ChatRoom> findByUser_Id(Long userId);

    long countByUser_Id(Long userId);

    /**
     * [docs/69 도우미] 캐릭터별 방 수 — 추천 동점 처리용 popularity 구간의 원천. 10분 캐시(HelperCatalogService).
     * 반환 행 = [characterId(Long), count(Long)]. V2 STORY 방(character NULL)은 제외된다.
     */
    @Query("SELECT r.character.id, COUNT(r) FROM ChatRoom r WHERE r.character IS NOT NULL GROUP BY r.character.id")
    List<Object[]> countRoomsGroupByCharacter();

    /** [Phase 6] CS 로그 뷰어 — 유저의 방 목록. */
    List<ChatRoom> findByUser_IdOrderByIdDesc(Long userId);

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [V1/Sandbox] character 기반 조회 (유지)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    @EntityGraph(attributePaths = {"user", "character"})
    Optional<ChatRoom> findWithMemberAndCharacterById(Long id);

    Optional<ChatRoom> findByUser_IdAndCharacter_Id(Long userId, Long characterId);

    Optional<ChatRoom> findByUser_IdAndCharacter_IdAndChatMode(Long userId, Long characterId, ChatMode chatMode);

    boolean existsByUser_IdAndCharacter_IdAndChatMode(Long userId, Long characterId, ChatMode chatMode);

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [V2 Story] world 기반 조회 (신규)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * V2 Story 진입 — World당 1방 unique 보장.
     * StoryCreateFlow 진입 시 기존 방 존재 여부 체크 + 입장.
     */
    //  [docs/73 §B-8] 「만약에」 가정 방도 chat_mode=STORY + 같은 user·world다. 단건 조회가 가정 방까지 잡으면
    //  Optional이 두 행에 걸려 예외가 나고, 목록은 가정 방을 본편처럼 띄운다 — 그래서 본편만 찾는 이름으로 바꿨다
    //  (구 이름은 남기지 않는다 — CLAUDE.md §2-6: 오버로드를 남기면 호출부가 조용히 낡은 경로로 컴파일된다).
    @EntityGraph(attributePaths = {"user", "world"})
    Optional<ChatRoom> findByUser_IdAndWorld_IdAndChatModeAndSimParentRoomIdIsNull(Long userId, WorldId worldId, ChatMode chatMode);

    /** [docs/73] 호출부 없음 — 본편 한정 이름으로만 둔다. */
    boolean existsByUser_IdAndWorld_IdAndChatModeAndSimParentRoomIdIsNull(Long userId, WorldId worldId, ChatMode chatMode);

    /** [2026-07-31 에픽 A] UGC 월드 STORY 방 — 'UGC 월드당 1방'(uk_user_ugc_world_mode) 진입점. [docs/73] 본편만. */
    @EntityGraph(attributePaths = {"user"})
    Optional<ChatRoom> findByUser_IdAndUgcWorldIdAndChatModeAndSimParentRoomIdIsNull(Long userId, Long ugcWorldId, ChatMode chatMode);

    /** [docs/73] 본편 방에서 갈라 낸 가정 방들 — 본편 초기화·덮어쓰기 때 함께 정리한다. */
    List<ChatRoom> findBySimParentRoomId(Long simParentRoomId);

    /**
     * [V2] World 기반 fetch 단일 조회 — ChatStreamService의 진입점.
     */
    @EntityGraph(attributePaths = {"user", "world"})
    Optional<ChatRoom> findWithMemberAndWorldById(Long id);

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  로비 — 모드별 분리 리스트
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * [V2] Continue 패널용 — Sandbox + Story 혼합. character와 world 둘 다 fetch.
     * 호출처에서 chatMode로 분기하여 어느 FK가 살아있는지 판단.
     */
    @EntityGraph(attributePaths = {"character", "world"})
    @Query("SELECT r FROM ChatRoom r WHERE r.user.id = :userId AND r.simParentRoomId IS NULL ORDER BY r.lastActiveAt DESC")
    List<ChatRoom> findMainRoomsByUserOrderByLastActiveAtDesc(@Param("userId") Long userId);   // [docs/73] 가정 방 제외(로비·보관함·이어가기)

    /**
     * 유저의 특정 모드 방들 — Theater 분리는 chatMode=THEATER 별도 처리. [docs/73] 가정 방 제외.
     */
    @EntityGraph(attributePaths = {"character", "world"})
    List<ChatRoom> findAllByUser_IdAndChatModeAndSimParentRoomIdIsNullOrderByLastActiveAtDesc(Long userId, ChatMode chatMode);

    /**
     * 유저의 Dialogue 그룹 (STORY/SANDBOX) — Continue 패널에서 Theater와 분리 표시. [docs/73] 가정 방 제외(호출부 없음).
     */
    @EntityGraph(attributePaths = {"character", "world"})
    @Query("SELECT r FROM ChatRoom r WHERE r.user.id = :userId " +
        "AND r.chatMode IN (com.spring.aichat.domain.enums.ChatMode.STORY, com.spring.aichat.domain.enums.ChatMode.SANDBOX) " +
        "AND r.simParentRoomId IS NULL " +
        "ORDER BY r.lastActiveAt DESC")
    List<ChatRoom> findDialogueRoomsByUser(@Param("userId") Long userId);
}