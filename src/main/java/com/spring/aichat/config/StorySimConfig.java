package com.spring.aichat.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** [docs/73] 스토리 시뮬레이터 노브 등록 — 기존 설정 클래스의 목록을 건드리지 않으려고 따로 둔다. */
@Configuration
@EnableConfigurationProperties(StorySimProperties.class)
public class StorySimConfig {
}
