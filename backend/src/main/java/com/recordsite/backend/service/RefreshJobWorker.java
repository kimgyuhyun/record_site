package com.recordsite.backend.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 전적 갱신 작업 큐(refresh:queue)의 단일 소비자.
 *
 * 전용 스레드 하나가 BLMOVE 로 잡을 처리 목록에 옮겨 그 puuid 의 최근 매치를 수집한다.
 * 실제 수집·증분·레이트리밋·부분실패 처리는 기존 MatchService 를 그대로 재사용하고,
 * 여기서는 잡 상태(PROCESSING/DONE/FAILED)와 진행률만 RefreshJobStore 로 갱신한다.
 *
 * 기동 및 루프 오류 후 처리 목록의 중단된 잡을 복구한다.
 * 큐가 비면 BLMOVE 가 블록(타임아웃까지 잠듦)하므로, 폴링과 달리 idle CPU 를 쓰지 않고
 * 작업이 들어오는 즉시 깨어나 처리한다. 종료는 SmartLifecycle.stop() 에서 인터럽트로 루프를 깨워 정리한다.
 */
@Slf4j
@Component
public class RefreshJobWorker implements SmartLifecycle {

    private final RefreshJobStore jobStore;
    private final MatchService matchService;
    private final boolean enabled;
    private final Duration blockTimeout;

    private volatile boolean running = false;
    private Thread worker;

    public RefreshJobWorker(
            RefreshJobStore jobStore,
            MatchService matchService,
            @Value("${riot.refresh.worker-enabled:true}") boolean enabled,
            @Value("${riot.refresh.block-timeout-seconds:1}") long blockTimeoutSeconds) {
        this.jobStore = jobStore;
        this.matchService = matchService;
        this.enabled = enabled;
        this.blockTimeout = Duration.ofSeconds(blockTimeoutSeconds);
    }

    @Override
    public void start() {
        if (!enabled || running) {
            return;
        }
        running = true;
        worker = new Thread(this::consumeLoop, "refresh-job-worker");
        worker.setDaemon(true);
        worker.start();
        log.info("전적 갱신 워커 시작");
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt(); // BLMOVE 대기 중인 스레드를 깨워 루프를 빠져나오게 한다
        }
        log.info("전적 갱신 워커 종료 요청");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void consumeLoop() {
        boolean recoveryNeeded = true;
        while (running) {
            try {
                if (recoveryNeeded) {
                    long requeued = jobStore.recover();
                    recoveryNeeded = false;
                    if (requeued > 0) {
                        log.warn("중단된 전적 갱신 작업 {}건을 다시 대기열에 넣음", requeued);
                    }
                }
                String jobId = jobStore.claim(blockTimeout);
                if (jobId != null) {
                    process(jobId);
                }
            } catch (Throwable e) { // 유일한 소비자가 Error로 종료되면 큐 전체가 멈춘다.
                if (!running) {
                    break;
                }
                recoveryNeeded = true;
                log.warn("갱신 워커 루프 오류, 잠시 후 계속: {}", e.toString());
                sleepQuietly();
            }
        }
    }

    private void process(String jobId) {
        String puuid = jobStore.markProcessing(jobId);
        if (puuid == null) {
            log.warn("만료 또는 소유권이 없는 대기 작업, 스킵: jobId={}", jobId);
            jobStore.release(jobId);
            return;
        }

        try {
            matchService.refreshMatchesByPuuid(puuid, new RefreshProgress() {
                @Override public void onTotal(int total) { jobStore.setTotal(jobId, total); }
                @Override public void onMatchDone() { jobStore.incrementDone(jobId); }
            });
        } catch (Exception e) {
            // 종료 중인 작업은 처리 목록에 남겨 다음 기동에서 복구한다.
            if (!running) {
                return;
            }
            log.warn("전적 갱신 실패: jobId={}, error={}", jobId, e.getMessage());
            jobStore.markFailed(jobId);
            jobStore.release(jobId);
            return;
        }
        if (!running) {
            return;
        }
        jobStore.markDone(jobId);
        jobStore.release(jobId);
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(1_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
