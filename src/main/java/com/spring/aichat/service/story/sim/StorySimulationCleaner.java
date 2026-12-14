package com.spring.aichat.service.story.sim;

import com.spring.aichat.domain.chat.ChatLogMongoRepository;
import com.spring.aichat.domain.chat.ChatRoom;
import com.spring.aichat.domain.chat.ChatRoomRepository;
import com.spring.aichat.domain.chat.StorySimulationRepository;
import com.spring.aichat.domain.chat.StoryV2StateRepository;
import com.spring.aichat.domain.heroine.CharacterPresenceRepository;
import com.spring.aichat.domain.heroine.ChatRoomHeroineRepository;
import com.spring.aichat.service.MemoryService;
import com.spring.aichat.service.story.HeroineMemoryService;
import com.spring.aichat.service.story.OffscreenNotificationService;
import com.spring.aichat.service.story.RelationPromotionService;
import com.spring.aichat.service.cache.RedisCacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * [docs/73 §B-8] 본편 초기화·덮어쓰기·리셋 때 그 본편에서 갈라 낸 가정 방을 통째로 지운다 —
 * 가정 방 행·히로인·프레즌스·기억·서사 상태·Mongo 로그·{@code story_simulations} 행.
 *
 * <p>호출부의 트랜잭션 안에서 돈다(본편 리셋과 한 단위). Mongo 삭제는 트랜잭션 밖이라 JPA가 롤백돼도 되돌려지지 않는다 —
 * 그 경우 가정 방 행은 남고 로그만 빈다(가정 방은 본편 목록에 뜨지 않으므로 유저 영향은 '그 가정 기록이 비었다'뿐).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StorySimulationCleaner {

    private final ChatRoomRepository chatRoomRepository;
    private final StorySimulationRepository simulationRepository;
    private final ChatRoomHeroineRepository heroineRepository;
    private final CharacterPresenceRepository presenceRepository;
    private final HeroineMemoryService heroineMemoryService;
    private final MemoryService memoryService;
    private final RelationPromotionService promotionService;
    private final OffscreenNotificationService notificationService;
    private final StoryV2StateRepository storyV2StateRepository;
    private final ChatLogMongoRepository chatLogMongoRepository;
    private final RedisCacheService cacheService;

    /** @return 지운 가정 방 수 */
    public int purgeSimulationsOf(Long parentRoomId) {
        List<ChatRoom> sims = chatRoomRepository.findBySimParentRoomId(parentRoomId);
        for (ChatRoom sim : sims) {
            Long simId = sim.getId();
            List<Long> castIds = heroineRepository.findByChatRoom_Id(simId).stream()
                .filter(h -> h.getCharacter() != null)
                .map(h -> h.getCharacter().getId())
                .toList();
            heroineRepository.deleteByChatRoom_Id(simId);
            presenceRepository.deleteByChatRoom_Id(simId);
            promotionService.clearEligibilitiesForRoom(simId);
            notificationService.clearNotificationsForRoom(simId);
            heroineMemoryService.clearMemoriesForRoom(simId, castIds);
            memoryService.clearMemories(simId);
            storyV2StateRepository.deleteByRoomId(simId);
            chatLogMongoRepository.deleteByRoomId(simId);
            cacheService.evictRoomOwner(simId);
            cacheService.evictRoomInfo(simId);
        }
        heroineRepository.flush();
        presenceRepository.flush();
        if (!sims.isEmpty()) chatRoomRepository.deleteAll(sims);
        simulationRepository.deleteByParentRoomId(parentRoomId);
        if (!sims.isEmpty()) {
            log.info("🧹 [STORY-SIM] 본편 정리에 딸린 가정 방 삭제 | parent={} sims={}", parentRoomId, sims.size());
        }
        return sims.size();
    }
}
