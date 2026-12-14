package com.spring.aichat.domain.chat;

import com.spring.aichat.domain.enums.ChatRole;
import com.spring.aichat.domain.enums.EmotionTag;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;

import java.time.LocalDateTime;

/**
 * [Phase 5] ChatLog MongoDB Document
 *
 * RDB(JPA)에서 MongoDB로 마이그레이션된 채팅 로그 엔티티.
 *
 * [마이그레이션 근거]
 * - Append-Only: 한 번 저장되면 수정되지 않는 시계열 데이터
 * - 고볼륨: 유저당 수천~수만 건 축적, RDB 테이블 비대화 원인 1위
 * - No JOIN: ChatRoom과의 관계가 roomId 조회로 충분 (FK 불필요)
 * - 시계열 쿼리 특화: {roomId, createdAt} 복합 인덱스로 최적 커버
 *
 * [인덱스 설계]
 * 1. {roomId: 1, createdAt: -1} — 가장 빈번한 쿼리 (최근 로그 조회, 페이지네이션)
 * 2. {roomId: 1, role: 1, createdAt: -1} — 역할별 필터 (메모리 트리거 판단, 마지막 유저 메시지 조회)
 * 3. {rating: 1, createdAt: -1} — [Phase 5.2] RLHF 데이터 ETL용 (평가된 문서만 효율적 추출)
 *
 * [Phase 5.1] rating 필드 추가 — RLHF 데이터 수집용
 * [Phase 5.2] dislikeReason 필드 추가 — 싫어요 사유 카테고리
 * [Phase 5.5-IT] innerThought + thoughtUnlocked 필드 추가 — 속마음 시스템
 */
@Document(collection = "chat_logs")
@CompoundIndexes({
    @CompoundIndex(name = "idx_room_created", def = "{'roomId': 1, 'createdAt': -1}"),
    @CompoundIndex(name = "idx_room_role_created", def = "{'roomId': 1, 'role': 1, 'createdAt': -1}"),
    @CompoundIndex(name = "idx_rating_created", def = "{'rating': 1, 'createdAt': -1}")
})
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatLogDocument {

    @Id
    private String id;

    @Field("roomId")
    private Long roomId;

    @Field("role")
    private ChatRole role;

    @Field("rawContent")
    private String rawContent;

    @Field("cleanContent")
    private String cleanContent;

    @Field("emotionTag")
    private EmotionTag emotionTag;

    @Field("audioUrl")
    private String audioUrl;

    /**
     * [Phase 5.1] RLHF 유저 평가
     * - "LIKE": 좋아요
     * - "DISLIKE": 싫어요
     * - null: 미평가
     *
     * ASSISTANT 메시지에만 적용. USER/SYSTEM 메시지에는 항상 null.
     */
    @Field("rating")
    private String rating;

    /**
     * [Phase 5.2] 싫어요 사유 카테고리
     * rating == "DISLIKE"일 때만 유효.
     *
     * 값: OOC | HALLUCINATION | BORING | REPETITIVE | CONTEXT_MISMATCH | OTHER | null
     */
    @Field("dislikeReason")
    private String dislikeReason;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Phase 5.5-IT] 속마음 시스템
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 캐릭터의 속마음 텍스트 (LLM inner_thought 필드에서 추출)
     * - ASSISTANT 메시지에만 존재 가능
     * - LLM이 "겉과 속이 다를 때만" 생성하므로 대부분 null
     * - 보안: 프론트에 전달 시 해금(thoughtUnlocked=true) 전까지 텍스트 은닉
     */
    @Field("innerThought")
    private String innerThought;

    /**
     * 속마음 해금 여부
     * - false: 유저 미해금 (프론트에 hasInnerThought=true 플래그만 전달)
     * - true: 유저가 에너지 소모하여 해금 완료 (실제 텍스트 전달)
     */
    @Field("thoughtUnlocked")
    @Builder.Default
    private boolean thoughtUnlocked = false;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Phase 5.5-Fix] 3-Layer 통일 리팩토링
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 시스템 내부 메시지 은닉 플래그
     * - true: SYSTEM_DIRECTOR, TIME_SKIP 등 프론트에 노출하면 안 되는 메시지
     * - false: 일반 메시지 (기본값)
     * LLM 히스토리 구축 시에는 hidden=true여도 포함하되, 프론트 조회 시 필터링.
     */
    @Field("hidden")
    @Builder.Default
    private boolean hidden = false;

    /**
     * ASSISTANT 메시지의 구조화된 씬 데이터 (JSON 배열)
     * 재로딩 시 씬별 분리 + 나레이션 + speaker 복원에 사용.
     * 예: [{"speaker":null,"narration":"...","dialogue":"..."},{"speaker":"점원","narration":"...","dialogue":"..."}]
     */
    @Field("scenesJson")
    private String scenesJson;

    /** [Bug-Restore] 디렉터 자율 선택지 JSON (V2 ASSISTANT만) — 새로고침 복원용. List<String> 직렬화. */
    private String dialogueOptionsJson;

    /**
     * [docs/55 Carry-Over] 자유 모드(SANDBOX) 방에서 <b>복사해 온</b> 로그면 원본 roomId, 이 방에서 생성된 로그면 null.
     * 쓰임: ① 오프닝 멱등 가드(이식 로그는 제외) ② 엔딩 유예의 유저 턴 카운트(이식 로그 제외)
     * ③ 프론트 구분선("자유 모드에서 이어진 기록"). 구 문서는 필드가 없어 {@code IsNull} 질의에 자연 포함된다.
     */
    @Field("importedFromRoomId")
    private Long importedFromRoomId;

    /**
     * [채팅 무대 · docs/70 M-15] 이 턴에 실제로 바뀐 관계 수치(ASSISTANT만). 바뀐 것이 없거나 구 문서면 null.
     * 지난 대화에 "호감 +4" 같은 표시를 다시 보여 주는 데 쓴다. 과거 문서에는 없다(소급 계산하지 않는다).
     */
    @Field("statDeltas")
    private java.util.List<TurnStatDelta> statDeltas;

    @CreatedDate
    @Field("createdAt")
    private LocalDateTime createdAt;

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Phase 5.1] Rating 업데이트
    //  [Phase 5.2] DislikeReason 업데이트
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 평가 업데이트 (토글 가능: 같은 값 재전송 → null로 해제)
     */
    public void updateRating(String newRating) {
        if (newRating != null && newRating.equals(this.rating)) {
            this.rating = null;
        } else {
            this.rating = newRating;
        }
    }

    /**
     * [Phase 5.2] 싫어요 사유 업데이트
     */
    public void updateDislikeReason(String reason) {
        this.dislikeReason = reason;
    }

    /** [docs/70 M-15] 저장 전에 이 턴의 관계 수치 변화를 붙인다. 비어 있으면 칸을 두지 않는다(null). */
    public void attachStatDeltas(java.util.List<TurnStatDelta> deltas) {
        this.statDeltas = (deltas == null || deltas.isEmpty()) ? null : java.util.List.copyOf(deltas);
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Phase 5.5-IT] 속마음 해금
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /**
     * 속마음 존재 여부 (텍스트가 있는지)
     */
    public boolean hasInnerThought() {
        return this.innerThought != null && !this.innerThought.isBlank();
    }

    /**
     * 속마음 해금 처리
     */
    public void unlockThought() {
        this.thoughtUnlocked = true;
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  Static Factory Methods (기존 ChatLog 인터페이스 호환)
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    public static ChatLogDocument user(Long roomId, String message) {
        return ChatLogDocument.builder()
            .roomId(roomId)
            .role(ChatRole.USER)
            .rawContent(message)
            .cleanContent(message)
            .emotionTag(EmotionTag.NEUTRAL)
            .build();
    }

    public static ChatLogDocument assistant(Long roomId, String raw, String clean, EmotionTag emotionTag) {
        return ChatLogDocument.builder()
            .roomId(roomId)
            .role(ChatRole.ASSISTANT)
            .rawContent(raw)
            .cleanContent(clean)
            .emotionTag(emotionTag)
            .build();
    }

    public static ChatLogDocument system(Long roomId, String introNarration) {
        return ChatLogDocument.builder()
            .roomId(roomId)
            .role(ChatRole.SYSTEM)
            .rawContent(introNarration)
            .cleanContent(introNarration)
            .emotionTag(EmotionTag.NEUTRAL)
            .build();
    }

    /**
     * [Phase 5.5-Fix] 숨겨진 시스템 메시지 (SYSTEM_DIRECTOR, TIME_SKIP 등)
     * - 프론트 로그 조회 시 필터링됨 (hidden=true)
     * - LLM 히스토리 구축 시에는 정상 포함
     */
    public static ChatLogDocument hiddenSystem(Long roomId, String content) {
        return ChatLogDocument.builder()
            .roomId(roomId)
            .role(ChatRole.SYSTEM)
            .rawContent(content)
            .cleanContent(content)
            .emotionTag(EmotionTag.NEUTRAL)
            .hidden(true)
            .build();
    }

    /**
     * [Phase 5.5-Fix] 숨겨진 유저 액션 메시지 (EVENT_START 등)
     * - rawContent: 원본 (LLM 컨텍스트용)
     * - cleanContent: 유저가 읽을 수 있는 정제된 텍스트
     * - 프론트 로그 조회 시 필터링됨 (hidden=true)
     */
    public static ChatLogDocument hiddenUser(Long roomId, String raw, String clean) {
        return ChatLogDocument.builder()
            .roomId(roomId)
            .role(ChatRole.USER)
            .rawContent(raw)
            .cleanContent(clean)
            .emotionTag(EmotionTag.NEUTRAL)
            .hidden(true)
            .build();
    }

    public static ChatLogDocument of(Long roomId, ChatRole role, String raw, String clean,
                                     EmotionTag emotion, String audioUrl) {
        return ChatLogDocument.builder()
            .roomId(roomId)
            .role(role)
            .rawContent(raw)
            .cleanContent(clean)
            .emotionTag(emotion)
            .audioUrl(audioUrl)
            .build();
    }

    /**
     * [Phase 5.5-IT] 속마음 포함 ASSISTANT 메시지 팩토리
     * [Phase 5.5-Fix] scenesJson 추가 — 구조화된 씬 데이터 보존
     */
    public static ChatLogDocument assistantWithThought(Long roomId, String raw, String clean,
                                                       EmotionTag emotion, String audioUrl,
                                                       String innerThought, String scenesJson) {
        return assistantWithThought(roomId, raw, clean, emotion, audioUrl, innerThought, scenesJson, null);
    }

    /** [Bug-Restore] dialogueOptionsJson 포함 버전 — V2 디렉터 선택지 복원용. */
    public static ChatLogDocument assistantWithThought(Long roomId, String raw, String clean,
                                                       EmotionTag emotion, String audioUrl,
                                                       String innerThought, String scenesJson,
                                                       String dialogueOptionsJson) {
        return ChatLogDocument.builder()
            .dialogueOptionsJson(dialogueOptionsJson)
            .roomId(roomId)
            .role(ChatRole.ASSISTANT)
            .rawContent(raw)
            .cleanContent(clean)
            .emotionTag(emotion)
            .audioUrl(audioUrl)
            .innerThought(innerThought)
            .thoughtUnlocked(false)
            .scenesJson(scenesJson)
            .build();
    }

    /** 하위 호환: scenesJson 없는 버전 */
    public static ChatLogDocument assistantWithThought(Long roomId, String raw, String clean,
                                                       EmotionTag emotion, String audioUrl,
                                                       String innerThought) {
        return assistantWithThought(roomId, raw, clean, emotion, audioUrl, innerThought, null);
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [docs/55 Carry-Over] 자유 모드 로그 이식
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** 자유 모드 방에서 복사된(또는 이식 배치의 브리지) 로그인지. */
    public boolean isImported() {
        return this.importedFromRoomId != null;
    }

    /**
     * 자유 모드 로그 1건을 스토리 방으로 복사한다.
     *
     * <p><b>id를 선지정</b>한다 — Spring Data 감사({@code @EnableMongoAuditing})는 새 엔티티(id==null)의
     * {@code @CreatedDate}를 <i>무조건</i> now로 덮어쓰므로, 원본 createdAt(=정렬·히스토리 창의 좌표)을
     * 지키려면 저장 전에 id를 넣어 isNew=false로 만들어야 한다. 평가·사유·TTS 오디오는 원본 방 귀속이라 비운다.
     */
    public static ChatLogDocument copyForCarryOver(ChatLogDocument src, Long targetRoomId) {
        return ChatLogDocument.builder()
            .id(new ObjectId().toHexString())
            .roomId(targetRoomId)
            .role(src.getRole())
            .rawContent(src.getRawContent())
            .cleanContent(src.getCleanContent())
            .emotionTag(src.getEmotionTag())
            .innerThought(src.getInnerThought())
            .thoughtUnlocked(src.isThoughtUnlocked())
            .scenesJson(src.getScenesJson())
            .dialogueOptionsJson(src.getDialogueOptionsJson())
            .statDeltas(src.getStatDeltas())
            .hidden(false)
            .importedFromRoomId(src.getRoomId())
            .createdAt(src.getCreatedAt())
            .build();
    }

    /**
     * [docs/73 스토리 시뮬레이터] 로그 1건을 다른 방으로 복사한다 — 본편→가정 방(맥락 6건), 가정 방→본편(있었던 일로).
     *
     * <p>{@link #copyForCarryOver}와 다른 점: ① {@code hidden}을 보존한다(숨은 {@code [ACTION:]} 로그가 화면에 뜨지 않게)
     * ② {@code createdAt}을 호출부가 정한다(편입 시 원본 시각을 두면 본편 기록 사이에 끼어든다 — B-5)
     * ③ {@code statDeltas}는 호출부가 비울지 정한다(±5 상한 적용값과 어긋나므로 편입 때는 비운다)
     * ④ {@code importedFromRoomId}도 호출부가 정한다. id는 선지정한다(감사가 createdAt을 덮지 않게).
     */
    public static ChatLogDocument copyForSimulation(ChatLogDocument src, Long targetRoomId, LocalDateTime createdAt,
                                                    boolean keepStatDeltas, Long importedFromRoomId) {
        return ChatLogDocument.builder()
            .id(new ObjectId().toHexString())
            .roomId(targetRoomId)
            .role(src.getRole())
            .rawContent(src.getRawContent())
            .cleanContent(src.getCleanContent())
            .emotionTag(src.getEmotionTag())
            .innerThought(src.getInnerThought())
            .thoughtUnlocked(src.isThoughtUnlocked())
            .scenesJson(src.getScenesJson())
            .dialogueOptionsJson(src.getDialogueOptionsJson())
            .statDeltas(keepStatDeltas ? src.getStatDeltas() : null)
            .hidden(src.isHidden())
            .importedFromRoomId(importedFromRoomId)
            .createdAt(createdAt)
            .build();
    }

    /**
     * 이식 경계 나레이션(가시 SYSTEM 로그). UI 구분선 + LLM 히스토리에 "여기부터 이 세계"라는 경계 신호.
     * 이식 배치의 일부이므로 {@code importedFromRoomId}를 찍어 오프닝 가드·유저 턴 카운트에서 함께 제외된다.
     * createdAt을 명시(마지막 이식 로그 직후)해 정렬이 결정적이 되도록 id를 선지정한다.
     */
    public static ChatLogDocument carryOverBridge(Long roomId, String narration, Long sourceRoomId,
                                                  LocalDateTime createdAt) {
        return ChatLogDocument.builder()
            .id(new ObjectId().toHexString())
            .roomId(roomId)
            .role(ChatRole.SYSTEM)
            .rawContent(narration)
            .cleanContent(narration)
            .emotionTag(EmotionTag.NEUTRAL)
            .importedFromRoomId(sourceRoomId)
            .createdAt(createdAt)
            .build();
    }
}