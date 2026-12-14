package com.spring.aichat.service.story.sim;

import com.spring.aichat.domain.chat.StorySimulation;
import com.spring.aichat.domain.chat.StorySimulationRepository;
import com.spring.aichat.exception.BusinessException;
import com.spring.aichat.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * [docs/73 §B-7] 턴 파이프라인({@code ChatStreamServiceV2})이 가정 방에서 쓰는 훅 — 본편 방에서는 호출되지 않는다
 * (호출부가 {@code room.isSimulation()}으로 직접 거른다).
 *
 * <p>{@code StorySimulationService}와 분리한 이유: 그 서비스는 오프닝을 위해 {@code ChatStreamServiceV2}를 쓰지 않지만
 * 컨트롤러가 둘 다 쓰므로, 턴 파이프라인이 시뮬레이터 서비스 전체(LLM·모더레이션·복제)를 끌어오지 않게 리포지토리만 쥔 얇은 층을 둔다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SimulationTurnSupport {

    private final StorySimulationRepository simulationRepository;

    /** 경로 위의 가정 메타(없으면 empty — 가정 방인데 행이 없으면 호출부가 SIM_FINISHED로 막는다). */
    public Optional<StorySimulation> findBySimRoom(Long simRoomId) {
        return simulationRepository.findFirstBySimRoomIdOrderByIdDesc(simRoomId);
    }

    /** 턴을 더 받을 수 있는지 — 아니면 {@code SIM_FINISHED}. TX-1 안에서 부르면 던진 예외가 차감을 롤백한다. */
    public StorySimulation requireAcceptsTurn(Long simRoomId) {
        StorySimulation sim = findBySimRoom(simRoomId)
            .orElseThrow(() -> new BusinessException(ErrorCode.SIM_FINISHED, "이 가정은 이미 끝났어요."));
        if (!sim.acceptsTurn()) {
            throw new BusinessException(ErrorCode.SIM_FINISHED,
                sim.isActive() ? "이 가정의 턴을 모두 썼어요. 이야기를 정리해 주세요." : "이 가정은 이미 끝났어요.");
        }
        return sim;
    }

    /** 이번 유저 턴의 [SIMULATION] 블록. turn은 '이번에 진행할 턴' = 소비한 턴 + 1. */
    public String turnInjection(StorySimulation sim, String userName) {
        return SimulationPrompt.build(sim.getPremiseForPrompt(), "FREE".equals(sim.getInputMode()),
            sim.getQuestion(), sim.getTurn() + 1, sim.getMaxTurns(), sim.isClosing(), false, userName);
    }

    /** 첫 장면 열기 블록. 열 필요가 없으면 null. */
    public String openingInjection(StorySimulation sim, String userName) {
        if (sim == null || !sim.isActive() || !sim.isNeedsOpening()) return null;
        return SimulationPrompt.build(sim.getPremiseForPrompt(), "FREE".equals(sim.getInputMode()),
            sim.getQuestion(), 0, sim.getMaxTurns(), false, true, userName);
    }

    /** [SIMULATION] 블록과 NEXT_SCENE 등의 [USER_ACTION] 주입을 한 system 메시지로 합친다(§H 원문: 둘을 한 문자열로). */
    public static String combine(String simBlock, String actionInjection) {
        if (simBlock == null || simBlock.isBlank()) return actionInjection;
        if (actionInjection == null || actionInjection.isBlank()) return simBlock;
        return simBlock + "\n" + actionInjection;
    }

    /** TX-2 안에서 — 가정이 아직 진행 중인가(행 잠금으로 끝 정리와 직렬화). 행이 없으면 false. */
    public boolean isActive(Long simRoomId) {
        return findBySimRoom(simRoomId)
            .flatMap(s -> simulationRepository.findByIdForUpdate(s.getId()))
            .map(StorySimulation::isActive)
            .orElse(false);
    }

    /** TX-2 안에서 — 과금된 유저 턴 1회를 센다. 행 잠금으로 같은 방의 두 턴이 겹쳐도 한 번씩만 오른다. */
    public void countTurn(Long simRoomId) {
        findBySimRoom(simRoomId)
            .flatMap(s -> simulationRepository.findByIdForUpdate(s.getId()))
            .ifPresent(s -> {
                if (s.isActive()) {
                    s.countTurn();
                    log.info("🔮 [STORY-SIM] turn {}/{} | sim={} room={}", s.getTurn(), s.getMaxTurns(), s.getId(), simRoomId);
                }
            });
    }

    /** TX-2 안에서 — 첫 장면을 열었다. */
    public void markOpened(Long simRoomId) {
        findBySimRoom(simRoomId)
            .flatMap(s -> simulationRepository.findByIdForUpdate(s.getId()))
            .ifPresent(StorySimulation::markOpened);
    }

    /** 본편 밖 무대 키 — 디렉터의 장소 이동·동적 배경 생성을 건너뛸 대상. */
    public static boolean isSimStageKey(String locationKey) {
        return locationKey != null && locationKey.startsWith(StorySimulationService.STAGE_KEY_PREFIX);
    }
}
