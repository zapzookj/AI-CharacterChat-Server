package com.spring.aichat.controller;

import com.spring.aichat.dto.story.StorySimDtos.ResolveRequest;
import com.spring.aichat.dto.story.StorySimDtos.SimView;
import com.spring.aichat.dto.story.StorySimDtos.StandInRequest;
import com.spring.aichat.dto.story.StorySimDtos.StandInResponse;
import com.spring.aichat.dto.story.StorySimDtos.StartRequest;
import com.spring.aichat.exception.RateLimitException;
import com.spring.aichat.security.ApiRateLimiter;
import com.spring.aichat.service.story.ChatStreamServiceV2;
import com.spring.aichat.service.story.sim.StorySimulationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * [docs/73 §H-3] 스토리 시뮬레이터 「만약에…」 API — 계약 표 그대로. 기본 경로는 스토리 V2와 같다.
 *
 * <pre>
 * GET  /rooms/{roomId}/sim/materials     재료(스위치 꺼짐이면 {"enabled":false})
 * POST /rooms/{roomId}/sims              가정 시작 → SimView (열린 가정이 있으면 409 SIM_ALREADY_ACTIVE)
 * GET  /rooms/{roomId}/sims              이 본편의 가정 목록(최신 먼저)
 * GET  /sims/{simId}                     SimView
 * POST /sims/{simId}/opening/stream      첫 장면(SSE — messages/stream과 같은 이벤트), 무과금·턴 미계산
 * POST /sims/{simId}/stand-in            {tone?} → {line} 대역 한 줄(무과금)
 * POST /sims/{simId}/check               답 판정(물음이 있고 4턴 이후) → SimView
 * POST /sims/{simId}/end                 끝 정리 → SimView(result 포함). 실패하지 않는다
 * POST /sims/{simId}/resolve             {how: CANON|DREAM|DISCARD} → SimView
 * </pre>
 * 가정 방의 턴은 본편과 같은 {@code POST /rooms/{simRoomId}/messages/stream}으로 보낸다(과금 동일, 끝나면 409/SSE SIM_FINISHED).
 *
 * <p>방 단위 엔드포인트는 기존 관례대로 {@code @authGuard.checkRoomOwnership}을 건다. 가정 단위는 서비스가 행의 userId로 확인하고,
 * 남의 가정이면 존재를 드러내지 않게 404로 답한다. 이 컨트롤러는 JPA를 직접 만지지 않는다(OSIV 커넥션 점유 회피 — SimDbWorker).
 */
@RestController
@Slf4j
@RequiredArgsConstructor
@RequestMapping("/api/v1/v2/story")
public class StorySimController {

    private final StorySimulationService simulationService;
    private final ChatStreamServiceV2 chatStreamServiceV2;
    private final ApiRateLimiter rateLimiter;

    @GetMapping("/rooms/{roomId}/sim/materials")
    @PreAuthorize("@authGuard.checkRoomOwnership(#roomId, principal.subject)")
    public Object materials(@PathVariable Long roomId, Authentication authentication) {
        return simulationService.materials(roomId, authentication.getName());
    }

    @PostMapping("/rooms/{roomId}/sims")
    @PreAuthorize("@authGuard.checkRoomOwnership(#roomId, principal.subject)")
    public SimView start(@PathVariable Long roomId, @RequestBody StartRequest request, Authentication authentication) {
        throttle(authentication);
        return simulationService.start(roomId, authentication.getName(), request);
    }

    @GetMapping("/rooms/{roomId}/sims")
    @PreAuthorize("@authGuard.checkRoomOwnership(#roomId, principal.subject)")
    public List<SimView> list(@PathVariable Long roomId, Authentication authentication) {
        return simulationService.list(roomId, authentication.getName());
    }

    @GetMapping("/sims/{simId}")
    public SimView get(@PathVariable Long simId, Authentication authentication) {
        return simulationService.get(simId, authentication.getName());
    }

    /**
     * 첫 장면 — 본편 오프닝과 같은 경로({@code ChatStreamServiceV2.generateOpeningStream})를 가정 방 id로 돈다.
     * SSE 이벤트는 messages/stream과 같다: {@code first_scene} → {@code final_result}, 실패는 {@code error}.
     * 열 필요가 없으면(HERE 시작·이미 열림) 이벤트 없이 완료된다.
     */
    @PostMapping(value = "/sims/{simId}/opening/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter openingStream(@PathVariable Long simId, Authentication authentication) {
        Long simRoomId = simulationService.simRoomIdForOpening(simId, authentication.getName());
        SseEmitter emitter = new SseEmitter(150_000L);
        emitter.onTimeout(() -> {
            log.warn("⏱️ [SIM-OPENING] Emitter timeout: simId={}", simId);
            emitter.complete();
        });
        emitter.onError(ex -> log.warn("⚠️ [SIM-OPENING] Emitter error: simId={} | {}", simId, ex.getMessage()));
        chatStreamServiceV2.generateOpeningStream(simRoomId, emitter);
        return emitter;
    }

    @PostMapping("/sims/{simId}/stand-in")
    public StandInResponse standIn(@PathVariable Long simId,
                                   @RequestBody(required = false) StandInRequest request,
                                   Authentication authentication) {
        throttle(authentication);
        return simulationService.standIn(simId, authentication.getName(), request != null ? request.tone() : null);
    }

    @PostMapping("/sims/{simId}/check")
    public SimView check(@PathVariable Long simId, Authentication authentication) {
        throttle(authentication);
        return simulationService.check(simId, authentication.getName());
    }

    @PostMapping("/sims/{simId}/end")
    public SimView end(@PathVariable Long simId, Authentication authentication) {
        throttle(authentication);
        return simulationService.end(simId, authentication.getName());
    }

    @PostMapping("/sims/{simId}/resolve")
    public SimView resolve(@PathVariable Long simId, @RequestBody ResolveRequest request, Authentication authentication) {
        return simulationService.resolve(simId, authentication.getName(), request != null ? request.how() : null);
    }

    /**
     * 보조 호출(Haiku)을 부르는 엔드포인트만 — 시뮬레이터 전용 버킷(sim_aux, 6회/5초).
     * ⚠ chat_send 버킷을 쓰지 마라: 지켜보기는 대역 직후 바로 턴을 보내므로 같은 버킷이면 턴이 429가 된다.
     */
    private void throttle(Authentication authentication) {
        if (rateLimiter.checkSimAux(authentication.getName())) {
            throw new RateLimitException("요청이 너무 빠릅니다.", 3);
        }
    }
}
