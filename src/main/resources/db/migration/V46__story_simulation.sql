-- V46 · 스토리 시뮬레이터 「만약에…」 스키마 (docs/73 §B-8 · §H-3 · §H-4)
--
-- 1) chat_rooms.sim_parent_room_id — 갈라 낸 가정 방이면 본편 방 id, 본편이면 NULL. FK 없는 BIGINT(V2 관례).
-- 2) '세계관당 스토리 방 1개' 두 유일 규칙을 "본편 방(sim_parent_room_id IS NULL)에 한해 유일"한
--    부분 유니크 인덱스로 교체한다. 두 규칙은 태생이 다르다:
--      · uk_user_world_mode     — Hibernate(ddl-auto=update)가 만든 테이블 CONSTRAINT. 환경에 따라
--                                  자동 이름으로 있을 수 있어, 같은 세 컬럼의 UNIQUE 제약을 전수로 떨군다.
--      · uk_user_ugc_world_mode — V18의 UNIQUE INDEX(술어 없음). 엔티티 @UniqueConstraint로도 선언돼 있어
--                                  환경에 따라 제약으로 있을 수 있다 — 같은 방식으로 함께 처리한다.
--    같은 이름으로 부분 인덱스를 다시 만든다. 엔티티의 @UniqueConstraint 두 개는 같은 릴리즈의 코드 커밋에서 뗀다
--    (남겨 두면 ddl-auto=update가 원래 제약을 다시 만들려 들 수 있다 — CLAUDE.md §2-0).
-- 3) story_simulations — 가정 1편의 메타(전제·물음·턴·결과·남긴 방법).
--    status 등은 일반 VARCHAR다(@Enumerated 미사용) — Hibernate enum CHECK 함정(CLAUDE.md §2-7)을 피한다.
--
-- 전부 멱등(IF EXISTS / IF NOT EXISTS) — 운영은 ddl-auto=update라 컬럼·테이블이 이 파일보다 먼저/나중에 생길 수 있다.
--
-- ── 되돌리기(수동 실행용 · 순서 중요) ──────────────────────────────────────────────
--   -- ① 가정 방과 그 딸린 행을 먼저 지운다(남아 있으면 원래 유니크가 서지 않는다).
--   DELETE FROM character_presences    WHERE chat_room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM chat_room_heroines     WHERE chat_room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM heroine_memory_summaries WHERE room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM memory_summaries       WHERE room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM scene_illustrations    WHERE chat_room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM offscreen_notifications WHERE chat_room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM relation_promotion_eligibilities WHERE chat_room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   DELETE FROM story_v2_state         WHERE room_id IN (SELECT room_id FROM chat_rooms WHERE sim_parent_room_id IS NOT NULL);
--   -- tts_response_audio(room_id, FK 없음)는 지우지 않는다 — 진행 중 작업의 환불·저장 객체 정리가 그 행을 쓴다.
--   --   가정 방 TTS가 있었다면 먼저 앱의 취소 경로(TtsService.cancelRoom)로 정리한 뒤 행을 지운다.
--   DELETE FROM chat_rooms             WHERE sim_parent_room_id IS NOT NULL;
--   -- (Mongo chat_logs의 가정 방 로그는 story_simulations.sim_room_id 목록으로 따로 지운다)
--   -- ② 원래 유일 규칙 복원
--   DROP INDEX IF EXISTS uk_user_world_mode;
--   DROP INDEX IF EXISTS uk_user_ugc_world_mode;
--   ALTER TABLE chat_rooms ADD CONSTRAINT uk_user_world_mode UNIQUE (user_id, world_id, chat_mode);
--   CREATE UNIQUE INDEX IF NOT EXISTS uk_user_ugc_world_mode ON chat_rooms (user_id, ugc_world_id, chat_mode);
--   -- ③ 표·컬럼 제거
--   DROP TABLE IF EXISTS story_simulations;
--   DROP INDEX IF EXISTS idx_room_sim_parent;
--   ALTER TABLE chat_rooms DROP COLUMN IF EXISTS sim_parent_room_id;
--   -- ④ flyway_schema_history에서 version='46' 행 삭제
-- ─────────────────────────────────────────────────────────────────────────────

-- 1) 가정 방 표지
ALTER TABLE chat_rooms ADD COLUMN IF NOT EXISTS sim_parent_room_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_room_sim_parent ON chat_rooms (sim_parent_room_id);

-- 2) 두 유일 규칙 → 본편 방 한정 부분 유니크 인덱스
DO $$
DECLARE
    r RECORD;
BEGIN
    -- 2-a) 같은 세 컬럼의 UNIQUE 제약(이름 무관) 전수 제거
    FOR r IN
        SELECT c.conname
          FROM pg_constraint c
         WHERE c.conrelid = 'chat_rooms'::regclass
           AND c.contype = 'u'
           AND (SELECT array_agg(a.attname::text ORDER BY a.attname::text)
                  FROM unnest(c.conkey) AS k(attnum)
                  JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum)
               IN (ARRAY['chat_mode', 'user_id', 'world_id']::text[],
                   ARRAY['chat_mode', 'ugc_world_id', 'user_id']::text[])
    LOOP
        EXECUTE format('ALTER TABLE chat_rooms DROP CONSTRAINT %I', r.conname);
    END LOOP;

    -- 2-b) 제약에 딸리지 않은 같은 세 컬럼의 UNIQUE 인덱스(이름 무관) 전수 제거
    FOR r IN
        SELECT ic.relname AS idxname
          FROM pg_index x
          JOIN pg_class ic ON ic.oid = x.indexrelid
         WHERE x.indrelid = 'chat_rooms'::regclass
           AND x.indisunique
           AND NOT x.indisprimary
           AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = x.indexrelid)
           AND (SELECT array_agg(a.attname::text ORDER BY a.attname::text)
                  FROM unnest(x.indkey::int2[]) AS k(attnum)
                  JOIN pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum)
               IN (ARRAY['chat_mode', 'user_id', 'world_id']::text[],
                   ARRAY['chat_mode', 'ugc_world_id', 'user_id']::text[])
    LOOP
        EXECUTE format('DROP INDEX %I', r.idxname);
    END LOOP;
END $$;

DROP INDEX IF EXISTS uk_user_world_mode;
DROP INDEX IF EXISTS uk_user_ugc_world_mode;

CREATE UNIQUE INDEX IF NOT EXISTS uk_user_world_mode
    ON chat_rooms (user_id, world_id, chat_mode)
    WHERE sim_parent_room_id IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uk_user_ugc_world_mode
    ON chat_rooms (user_id, ugc_world_id, chat_mode)
    WHERE sim_parent_room_id IS NULL;

-- 3) 가정 1편
CREATE TABLE IF NOT EXISTS story_simulations (
    id                    BIGSERIAL PRIMARY KEY,
    version               BIGINT       NOT NULL DEFAULT 0,
    user_id               BIGINT       NOT NULL,
    parent_room_id        BIGINT       NOT NULL,
    sim_room_id           BIGINT       NOT NULL,
    heroine_character_id  BIGINT,
    heroine_name          VARCHAR(100),
    status                VARCHAR(20)  NOT NULL,
    input_mode            VARCHAR(10)  NOT NULL,
    play_mode             VARCHAR(10)  NOT NULL,
    stand_in_tone         VARCHAR(10)  NOT NULL,
    where_kind            VARCHAR(20),
    twist_kind            VARCHAR(20),
    premise_text          VARCHAR(600) NOT NULL,
    premise_for_prompt    TEXT         NOT NULL,
    question              VARCHAR(200),
    answers_json          TEXT,
    bet                   VARCHAR(100),
    turn                  INTEGER      NOT NULL DEFAULT 0,
    max_turns             INTEGER      NOT NULL DEFAULT 8,
    closing               BOOLEAN      NOT NULL DEFAULT FALSE,
    needs_opening         BOOLEAN      NOT NULL DEFAULT FALSE,
    canon_eligible        BOOLEAN      NOT NULL DEFAULT FALSE,
    canon_blocked_reason  VARCHAR(100),
    place_name            VARCHAR(50),
    special_id            VARCHAR(30),
    imagined              BOOLEAN      NOT NULL DEFAULT FALSE,
    dial_axis             VARCHAR(20),
    dial_from             INTEGER,
    dial_to               INTEGER,
    result_title          VARCHAR(100),
    result_answer         VARCHAR(300),
    result_evidence       VARCHAR(500),
    result_bet_hit        BOOLEAN,
    result_dream_line     VARCHAR(500),
    stat_moves_json       TEXT,
    baseline_stats_json   TEXT,
    parent_day            INTEGER,
    created_at            TIMESTAMP(6) NOT NULL,
    ended_at              TIMESTAMP(6),
    resolved_at           TIMESTAMP(6)
);

-- 3-b) 검토·0단계 실험 반영(같은 V46 안 — 아직 운영 미적용). 표가 이미 있는 DB도 올라오도록 CREATE 뒤 ADD COLUMN으로 둔다.
--   parent_log_count    : 갈라 낸 시점 본편의 로그 수(지문). 본편이 그 뒤 진행됐으면 '있었던 일로'를 막는다.
--   canon_day           : '있었던 일로'를 고른 시점의 본편 날짜(하루 1회 판정 기준 — 시작 날짜가 아니다).
--   canon_logs_appended : '있었던 일로' 로그를 본편에 다 붙였는가(실패하면 다음 조회 때 다시 붙인다).
ALTER TABLE story_simulations ADD COLUMN IF NOT EXISTS parent_log_count BIGINT;
ALTER TABLE story_simulations ADD COLUMN IF NOT EXISTS canon_day INTEGER;
ALTER TABLE story_simulations ADD COLUMN IF NOT EXISTS canon_logs_appended BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_sim_parent_created ON story_simulations (parent_room_id, created_at);
CREATE INDEX IF NOT EXISTS idx_sim_room ON story_simulations (sim_room_id);
CREATE INDEX IF NOT EXISTS idx_sim_user ON story_simulations (user_id);
