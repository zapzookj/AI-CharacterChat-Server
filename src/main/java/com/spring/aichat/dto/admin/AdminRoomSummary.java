package com.spring.aichat.dto.admin;

/** CS 로그 뷰어 — 유저의 방 목록 행. */
public record AdminRoomSummary(
    Long roomId,
    String characterName,
    String chatMode,
    long logCount,
    // [docs/73] 「만약에」 가정 방이면 본편 방 id, 본편이면 null — CS 화면에서 가정 방을 구분한다(목록에서 빼지 않는다)
    Long simParentRoomId
) {}
