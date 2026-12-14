package com.spring.aichat.exception;

/**
 * 에러 코드 표준화
 *
 * [Phase 5] CONTENT_BLOCKED 추가 — 콘텐츠 모더레이션 차단
 */
public enum ErrorCode {
    BAD_REQUEST,
    NOT_FOUND,
    INSUFFICIENT_ENERGY,
    EXTERNAL_API_ERROR,
    INTERNAL_ERROR,

    // Phase 5: Payment
    PAYMENT_AMOUNT_MISMATCH,
    PAYMENT_ALREADY_PROCESSED,
    PAYMENT_VERIFICATION_FAILED,
    ORDER_NOT_FOUND,
    /**
     * [D-4.3 · 안건 6 (나)] 환불은 PortOne에서 완료됐고 주문도 REFUNDED로 기록됐으나 <b>혜택 회수 대상을 찾지 못했다</b>.
     * 트랜잭션은 롤백하지 않는다(유저 유리 원칙) — 대신 관리자가 사실을 모른 채 지나가지 않도록 예외로 올린다.
     */
    REFUND_CLAWBACK_FAILED,
    /**
     * [안건 4 (b)] 결제는 확정(PAID_UNDELIVERED)됐으나 재화 지급이 실패해 재시도 대기 중. FE는 이 코드를 '결제 실패'가
     * 아니라 '결제 완료 · 지급 대기'로 그리고 /confirm 재호출 버튼을 보여야 한다(재구매 유도 = 이중 결제).
     */
    PAYMENT_DELIVERY_PENDING,

    // Phase 5: Verification
    VERIFICATION_TOKEN_FAILED,
    VERIFICATION_DECRYPT_FAILED,
    VERIFICATION_UNDERAGE,
    VERIFICATION_DUPLICATE_CI,
    VERIFICATION_EXPIRED,
    VERIFICATION_ALREADY_DONE,

    FORBIDDEN, // Phase 5: Content Moderation
    CONTENT_BLOCKED,

    /**
     * [Phase 5.5 UX Polish · R4] 활성 Theater 세션 충돌 (모델 C-2).
     * 활성극이 있는데 새 극 시작 시 overwriteActive=true가 없으면 발생 → 409.
     * UI는 이 응답을 받으면 confirm 모달을 띄우고 overwriteActive=true로 재호출.
     */
    CONFLICT,

    /**
     * [Phase6/Tier4 / H-22] 클라이언트가 보낸 batchId 등 세션 상태가 서버 기준과
     * 어긋남 → 409. 클라이언트는 새로고침 또는 상태 재동기화 필요.
     */
    STALE_CLIENT_STATE,

    /**
     * [B-5.2] 과금되지 않은 배치를 소비하려 함 — 클라이언트는 {@code /next-batch}로
     * 그 배치를 정상 취득한 뒤 다시 시도해야 한다(FE가 자기 치유할 수 있도록 식별 가능한 코드로 둔다).
     *
     * <p>⚠ 이 코드가 **무증상 정지**가 되지 않게 하는 것이 중요하다 — FE는 이 코드를 만나면
     * {@code loadNextBatch()}로 복구하고, 그래도 실패하면 유저에게 보이는 에러를 띄워야 한다.
     * 현재 서버는 관측 모드(fail-open)라 이 코드를 던지지 않는다({@code theater.paid-batch-gate-enforced}).
     */
    UNPAID_BATCH,

    /**
     * [E-4.4] 이미 마감된 챕터에 {@code POST /chapter-end}가 다시 들어옴.
     *
     * <p>서버 입장에선 거부지만 <b>클라이언트 입장에선 이미 원하는 상태</b>다(챕터가 끝났다).
     * 그래서 FE는 이것을 에러 토스트로 띄우지 말고 <b>자기 치유</b>해야 한다 —
     * 응답이 유실된 재시도가 정확히 이 코드로 돌아오는데, 거기서 유저를 세우면
     * '마무리하는 중…' 오버레이에 영구히 갇힌다(E-1.1이 바로 그 증상이었다).
     *
     * <p>⚠ {@code UNPAID_BATCH}와 같은 계열의 규율 — 새 거부 코드를 만들 때는
     * FE 복구 경로를 <b>같은 커밋에서</b> 배선한다.
     */
    CHAPTER_ALREADY_FINALIZED,

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  [Story V2] 신규 에러 코드
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    /** World 마스터 조회 실패 → 404. */
    WORLD_NOT_FOUND,

    /**
     * 유저가 이미 같은 World에 V2 STORY 방을 가지고 있는데 overwriteExisting=false로
     * 신규 생성 요청 → 409. UI는 confirm 모달 후 overwriteExisting=true로 재호출.
     */
    STORY_V2_ROOM_EXISTS,

    /**
     * World에 시작 가능 장소가 시드되지 않음 → 500 (서버 결함).
     * StoryCreateFlow에서 시작 장소 폴백이 실패한 경우.
     */
    WORLD_LOCATION_MISSING,

    /**
     * 프리미엄 기능 (예: 자유 페르소나 BM) 미보유 → 402.
     */
    PREMIUM_REQUIRED,

    /**
     * [블록 B 페르소나] 시크릿 활성 요구에 페르소나 프로필 나이가 미달(미설정 포함) → 403.
     * 법적 성인인증(VERIFICATION_UNDERAGE)과 별개 — FE는 이 코드에 '나이를 수정할까요?'
     * 프로필 수정 제안 모달을 연결한다(UX는 부드럽게, 로직은 하드하게 — docs/14 #4).
     */
    PERSONA_UNDERAGE,

    /**
     * [INT-5 · B-8.2] 인증 자격 없음/만료 → <b>401</b>. 주 도달면은 {@code POST /auth/refresh}다 —
     * 쿠키 부재·RT 불일치·정지 계정·디코드 실패가 전부 {@code IllegalArgumentException}/{@code JwtException}이라
     * 핸들러가 없어 <b>정상적인 세션 만료가 5xx로 계상</b>되고 있었다.
     *
     * <p>⚠ 이 enum에 값을 추가할 때는 {@code GlobalExceptionHandler.handleBusiness}의 switch에도
     * <b>반드시 함께</b> 매핑을 넣어라. 그 switch는 {@code default -> 500}이라 값만 추가하면 다시 500이 된다 —
     * STALE_CLIENT_STATE·UNPAID_BATCH가 정확히 그렇게 새고 있었다(그 파일 주석 참조).
     *
     * <p>§2-7 비해당: ErrorCode는 어떤 엔티티에도 {@code @Enumerated(STRING)}으로 매핑돼 있지 않다
     * (domain 패키지 전수 grep 0건) — DB CHECK 제약과 무관하므로 마이그레이션이 필요 없다.
     */
    UNAUTHORIZED,

    /**
     * [프롬프트 실험실 1a · docs/67 §3] 저장·되돌리기·해제 요청의 baseVersion이 현재 라이브와 다르다(그사이 다른 저장) → <b>409</b>.
     * 어드민 화면은 "그사이 vN이 저장됨 — 비교"를 띄운다. 현재 라이브 번호는 {@code PromptLabExceptions.Conflict#currentLiveVersion()}이 들고 있다(1c 핸들러가 본문에 싣는다).
     */
    PROMPT_LAB_VERSION_CONFLICT,

    /** [docs/73 §H-3] 이 본편에 열린(진행 중이거나 끝났지만 남기지 않은) 「만약에」 가정이 이미 있다 → <b>409</b>. */
    SIM_ALREADY_ACTIVE,

    /** [docs/73 §H-3] 가정이 끝났거나 턴 상한(8)에 닿았다 — 더 보낼 수 없다 → <b>409</b>(SSE면 error 이벤트의 errorCode). */
    SIM_FINISHED,

    /** [docs/73] 유저 1인당 하루 가정 시작 상한(story.sim.daily-start-limit)을 넘었다 → <b>429</b>. */
    SIM_DAILY_LIMIT,

    /**
     * [프롬프트 실험실 1c] 설정 정적 검증 실패 → <b>400</b>. 응답 본문 {@code details.errors / details.warnings}에 블록·칸 대상별 이슈 목록.
     */
    PROMPT_LAB_INVALID_CONFIG,

    /**
     * [프롬프트 실험실 1c · docs/67 §2-5] 라이브 저장에 유효한 게이트 토큰이 없다(없음·만료·설정 불일치) → <b>400</b>.
     * 본문 {@code details.gate} = MISSING | EXPIRED | MISMATCH — 화면은 게이트를 다시 돌린다.
     */
    PROMPT_LAB_GATE_REQUIRED,

    /**
     * [프롬프트 실험실 1c · docs/67 §7] 라이브 저장·되돌리기·해제는 env 허용 목록({@code app.admin.prompt-publishers})의 관리자만 → <b>403</b>.
     */
    PROMPT_LAB_NOT_PUBLISHER
}