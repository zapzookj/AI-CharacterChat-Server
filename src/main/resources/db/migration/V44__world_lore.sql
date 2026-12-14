-- [2026-12-14] 공식 세계관 설정 본문 — 프롬프트 전용 긴 설정(어드민에서만 편집, 시드 비관리).
-- NULL/빈 값이면 프롬프트는 종전과 동일하다 (World.getPromptSetting).
ALTER TABLE worlds ADD COLUMN IF NOT EXISTS lore TEXT;
