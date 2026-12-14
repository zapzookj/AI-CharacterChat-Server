package com.spring.aichat.service.story.sim;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * [docs/73] 시뮬레이터 REST 엔드포인트의 DB 작업을 <b>요청 스레드 밖</b>에서 돌린다 — {@code PromptLabDbWorker}와 같은 이유.
 *
 * <p>open-in-view가 켜져 있어 요청 스레드에서 JPA를 한 번이라도 쓰면 그 커넥션을 요청이 끝날 때까지 쥔다.
 * 시뮬레이터의 시작·대역·판정·끝 정리는 Haiku 호출(수 초)을 사이에 끼고 있어 그동안 Hikari 커넥션을 쥐면 유저 턴이
 * 풀을 기다릴 수 있다. 그래서 DB 단계는 이 스레드(OSIV 바인딩 없음)의 트랜잭션에서 끝내고, 요청 스레드는 값만 받아 LLM을 부른다.
 * [미측정] Hikari 활성 연결 수로 실측하지 않았다.
 */
@Component
public class SimDbWorker {

    private final ExecutorService executor;

    public SimDbWorker() {
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "story-sim-db");
            t.setDaemon(true);
            return t;
        });
    }

    public <T> T call(Supplier<T> work) {
        CompletableFuture<T> f = CompletableFuture.supplyAsync(work, executor);
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof CompletionException && t.getCause() != null) t = t.getCause();
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new IllegalStateException(t);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
