package com.recordsite.backend.service;

import com.recordsite.backend.dto.RefreshJobDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.recordsite.backend.service.RefreshJobStore.PROCESSING_KEY;
import static com.recordsite.backend.service.RefreshJobStore.QUEUE_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataRedisTest(properties = "spring.data.redis.database=15")
class RefreshJobRecoveryTest {
    @Autowired StringRedisTemplate redis;
    @Value("${riot.refresh.block-timeout-seconds}") long blockTimeoutSeconds;
    RefreshJobStore store;
    MatchService matchService;
    RefreshJobWorker worker;
    final List<String> jobs = new ArrayList<>();
    final List<String> puuids = new ArrayList<>();

    @BeforeEach
    void prepare() {
        assertThat(redis.hasKey(QUEUE_KEY)).isFalse();
        assertThat(redis.hasKey(PROCESSING_KEY)).isFalse();
        store = new RefreshJobStore(redis, 120, 600, 3);
        matchService = mock(MatchService.class);
    }

    @AfterEach
    void cleanup() throws Exception {
        if (worker != null) {
            stopWorker();
        }
        for (String id : jobs) {
            redis.opsForList().remove(QUEUE_KEY, 0, id);
            redis.opsForList().remove(PROCESSING_KEY, 0, id);
            redis.delete("job:" + id);
        }
        for (String puuid : puuids) {
            redis.delete("refresh:lock:" + puuid);
        }
    }

    @Test
    void startupRecoversProcessingAndResetsProgress() throws Exception {
        String puuid = newPuuid();
        String id = submit(puuid);
        assertThat(claim()).isEqualTo(id);
        store.markProcessing(id);
        store.setTotal(id, 3);
        store.incrementDone(id);
        doAnswer(invocation -> {
            assertThat(store.find(id)).isEqualTo(new RefreshJobDto(id, "PROCESSING", 0, 0));
            RefreshProgress progress = invocation.getArgument(1);
            progress.onTotal(1);
            progress.onMatchDone();
            return 1;
        }).when(matchService).refreshMatchesByPuuid(eq(puuid), any());
        startWorker(store);
        awaitTerminal(id, "DONE");
        assertThat(store.find(id)).isEqualTo(new RefreshJobDto(id, "DONE", 1, 1));
        verify(matchService, times(1)).refreshMatchesByPuuid(eq(puuid), any());
    }

    @Test
    void claimedPendingJobReturnsBeforeWaitingJob() {
        String first = submit(newPuuid());
        String second = submit(newPuuid());
        assertThat(claim()).isEqualTo(first);
        assertThat(store.recover()).isOne();
        assertThat(claim()).isEqualTo(first);
        assertThat(claim()).isEqualTo(second);
    }

    @Test
    void thirdInterruptedAttemptFailsAndUnlocks() {
        String puuid = newPuuid();
        String id = submit(puuid);
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(claim()).isEqualTo(id);
            assertThat(store.markProcessing(id)).isEqualTo(puuid);
            assertThat(store.recover()).isEqualTo(attempt < 3 ? 1L : 0L);
        }
        assertThat(store.find(id).status()).isEqualTo("FAILED");
        assertThat(redis.hasKey("refresh:lock:" + puuid)).isFalse();
        assertThat(submit(puuid)).isNotEqualTo(id);
    }

    @Test
    void expiredAndDisownedJobsAreOnlyRemovedFromProcessing() {
        String expired = submit(newPuuid());
        assertThat(claim()).isEqualTo(expired);
        redis.expire("job:" + expired, Duration.ZERO);
        String puuid = newPuuid();
        String old = submit(puuid);
        assertThat(claim()).isEqualTo(old);
        store.markProcessing(old);
        redis.delete("refresh:lock:" + puuid);
        String current = submit(puuid);

        assertThat(store.recover()).isZero();
        assertThat(redis.hasKey(PROCESSING_KEY)).isFalse();
        assertThat(store.find(expired)).isNull();
        assertThat(store.find(old).status()).isEqualTo("PROCESSING");
        assertThat(redis.opsForValue().get("refresh:lock:" + puuid)).isEqualTo(current);
        assertThat(redis.opsForList().range(QUEUE_KEY, 0, -1)).containsExactly(current);
    }

    @Test
    void stopLeavesProcessingForNextWorker() throws Exception {
        String puuid = newPuuid();
        String id = submit(puuid);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw new IllegalStateException(e);
            }
            return 0;
        }).doReturn(0).when(matchService).refreshMatchesByPuuid(eq(puuid), any());
        startWorker(store);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        stopWorker();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(store.find(id).status()).isEqualTo("PROCESSING");
        assertThat(redis.opsForList().range(PROCESSING_KEY, 0, -1)).containsExactly(id);
        startWorker(store);
        awaitTerminal(id, "DONE");
        verify(matchService, times(2)).refreshMatchesByPuuid(eq(puuid), any());
    }

    @Test
    void collectionExceptionFailsWithoutRetry() throws Exception {
        String puuid = newPuuid();
        String id = submit(puuid);
        when(matchService.refreshMatchesByPuuid(eq(puuid), any())).thenThrow(new IllegalStateException("collection"));
        startWorker(store);
        awaitTerminal(id, "FAILED");
        verify(matchService, times(1)).refreshMatchesByPuuid(eq(puuid), any());
        assertThat(redis.hasKey(QUEUE_KEY)).isFalse();
    }

    @Test
    void completionRedisErrorRecoversWithoutRestart() throws Exception {
        String puuid = newPuuid();
        String id = submit(puuid);
        RefreshJobStore spyStore = spy(store);
        doThrow(new DataAccessResourceFailureException("temporary Redis error"))
                .doCallRealMethod().when(spyStore).markDone(id);
        startWorker(spyStore);
        awaitTerminal(id, "DONE");
        verify(matchService, times(2)).refreshMatchesByPuuid(eq(puuid), any());
    }

    @Test
    void collectionErrorDoesNotKillWorker() throws Exception {
        String puuid = newPuuid();
        String id = submit(puuid);
        when(matchService.refreshMatchesByPuuid(eq(puuid), any()))
                .thenThrow(new StackOverflowError("collection")).thenReturn(0);
        startWorker(store);
        awaitTerminal(id, "DONE");
        verify(matchService, times(2)).refreshMatchesByPuuid(eq(puuid), any());
    }

    // BLMOVE 대기가 명령 타임아웃보다 길면 빈 큐에서도 예외가 나고, 워커는 매번 복구부터 다시 한다.
    @Test
    void emptyQueueDoesNotFailWithConfiguredTimeouts() throws Exception {
        RefreshJobStore spyStore = spy(store);
        worker = new RefreshJobWorker(spyStore, matchService, true, blockTimeoutSeconds);
        worker.start();
        TimeUnit.SECONDS.sleep(5);
        verify(spyStore, atLeast(3)).claim(Duration.ofSeconds(blockTimeoutSeconds));
        verify(spyStore, times(1)).recover();
    }

    private String newPuuid() {
        String puuid = UUID.randomUUID().toString();
        puuids.add(puuid);
        return puuid;
    }

    private String submit(String puuid) {
        String id = store.submit(puuid).jobId();
        jobs.add(id);
        return id;
    }

    private String claim() {
        return store.claim(Duration.ofSeconds(1));
    }

    private void startWorker(RefreshJobStore workerStore) {
        worker = new RefreshJobWorker(workerStore, matchService, true, 1);
        worker.start();
    }

    private void stopWorker() throws Exception {
        Thread thread = (Thread) ReflectionTestUtils.getField(worker, "worker");
        worker.stop();
        await(() -> !thread.isAlive());
        worker = null;
    }

    private void awaitTerminal(String id, String status) throws Exception {
        await(() -> status.equals(store.find(id).status()) && !redis.hasKey(PROCESSING_KEY));
    }

    private void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
