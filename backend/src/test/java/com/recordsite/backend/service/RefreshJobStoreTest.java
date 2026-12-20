package com.recordsite.backend.service;

import com.recordsite.backend.dto.RefreshJobDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.recordsite.backend.service.RefreshJobStore.QUEUE_KEY;
import static com.recordsite.backend.service.RefreshJobStore.PROCESSING_KEY;
import static org.assertj.core.api.Assertions.*;

@DataRedisTest(properties = "spring.data.redis.database=15")
class RefreshJobStoreTest {
    @Autowired StringRedisTemplate redis;
    RefreshJobStore store;
    final String puuid = UUID.randomUUID().toString();
    final String lock = "refresh:lock:" + puuid;

    @BeforeEach
    void prepare() {
        assertThat(redis.hasKey(QUEUE_KEY)).isFalse();
        assertThat(redis.hasKey(PROCESSING_KEY)).isFalse();
        store = new RefreshJobStore(redis, 120, 600, 3);
    }

    @AfterEach
    void cleanup() {
        if (store == null) {
            return;
        }
        String owner = redis.opsForValue().get(lock);
        if (owner != null && puuid.equals(redis.opsForHash().get("job:" + owner, "puuid"))) {
            redis.delete("job:" + owner);
        }
        for (String id : redis.opsForList().range(QUEUE_KEY, 0, -1)) {
            if (id.equals(owner) || puuid.equals(redis.opsForHash().get("job:" + id, "puuid"))) {
                redis.opsForList().remove(QUEUE_KEY, 1, id);
                redis.delete("job:" + id);
            }
        }
        redis.delete(lock);
        for (String id : redis.opsForList().range(PROCESSING_KEY, 0, -1)) {
            if (id.equals(owner) || puuid.equals(redis.opsForHash().get("job:" + id, "puuid"))) {
                redis.opsForList().remove(PROCESSING_KEY, 1, id);
                redis.delete("job:" + id);
            }
        }
    }

    @Test
    void concurrentRequestsReturnOneVisibleJob() throws Exception {
        int count = 32;
        CyclicBarrier start = new CyclicBarrier(count);
        List<Future<RefreshJobDto>> replies = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(count)) {
            for (int i = 0; i < count; i++) {
                replies.add(executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return store.submit(puuid);
                }));
            }
            String id = replies.getFirst().get(10, TimeUnit.SECONDS).jobId();
            var pending = new RefreshJobDto(id, "PENDING", 0, 0);
            for (var reply : replies) {
                assertThat(reply.get(10, TimeUnit.SECONDS)).isEqualTo(pending);
            }
            assertThat(store.find(id)).isEqualTo(pending);
            assertThat(redis.opsForList().range(QUEUE_KEY, 0, -1)).containsExactly(id);
            assertThat(redis.getExpire("job:" + id)).isBetween(590L, 600L);
        }
    }

    @Test
    void invalidQueueTypeLeavesNoPartialSubmission() {
        assertThat(redis.opsForValue().setIfAbsent(QUEUE_KEY, puuid, Duration.ofMinutes(1))).isTrue();
        try {
            var before = redis.keys("job:*");
            assertThatThrownBy(() -> store.submit(puuid)).isInstanceOf(DataAccessException.class);
            assertThat(redis.hasKey(lock)).isFalse();
            assertThat(redis.keys("job:*")).isEqualTo(before);
            assertThat(redis.opsForValue().get(QUEUE_KEY)).isEqualTo(puuid);
        } finally {
            redis.delete(QUEUE_KEY);
        }
    }

    @Test
    void orphanLockNeverReturnsSyntheticJob() {
        redis.opsForValue().set(lock, "missing", Duration.ofSeconds(120));
        var job = store.submit(puuid);
        assertThat(store.find(job.jobId())).isEqualTo(job);
        assertThat(redis.opsForList().range(QUEUE_KEY, 0, -1)).containsExactly(job.jobId());
    }

    @Test
    void expiredJobCannotBeRecreated() {
        String id = store.submit(puuid).jobId();
        redis.expire("job:" + id, Duration.ZERO);
        store.markProcessing(id);
        store.setTotal(id, 3);
        store.incrementDone(id);
        store.markDone(id);
        store.markFailed(id);
        assertThat(redis.getExpire("job:" + id)).isEqualTo(-2);
    }

    @Test
    void duplicateReturnsLiveProgressWithExpiry() {
        String id = store.submit(puuid).jobId();
        store.markProcessing(id);
        store.setTotal(id, 3);
        store.incrementDone(id);
        assertThat(store.submit(puuid)).isEqualTo(new RefreshJobDto(id, "PROCESSING", 3, 1));
        assertThat(redis.getExpire("job:" + id)).isBetween(590L, 600L);
    }

    @Test
    void queueWaitCanOutlastCooldown() throws Exception {
        store = new RefreshJobStore(redis, 1, 10, 3);
        var pending = store.submit(puuid);
        TimeUnit.MILLISECONDS.sleep(1200);
        assertThat(store.submit(puuid)).isEqualTo(pending);
        assertThat(redis.opsForList().size(QUEUE_KEY)).isOne();
        assertThat(redis.getExpire(lock)).isBetween(1L, 9L);
    }

    @Test
    void processingRenewsBothKeysAndCompletionStartsCooldown() {
        String id = store.submit(puuid).jobId();
        assertThat(redis.getExpire(lock)).isBetween(590L, 600L);
        shortenRemainingLifetime(id);
        assertThat(store.markProcessing(id)).isEqualTo(puuid);
        assertThat(store.markProcessing(id)).isNull();
        assertRenewed(id);
        shortenRemainingLifetime(id);
        store.setTotal(id, 1);
        assertRenewed(id);
        shortenRemainingLifetime(id);
        store.incrementDone(id);
        assertRenewed(id);
        shortenRemainingLifetime(id);
        store.markDone(id);
        assertThat(redis.getExpire(lock)).isBetween(118L, 120L);
        assertThat(redis.getExpire("job:" + id)).isBetween(590L, 600L);
        assertThat(store.submit(puuid)).isEqualTo(new RefreshJobDto(id, "DONE", 1, 1));
        store.markFailed(id);
        assertThat(store.find(id).status()).isEqualTo("DONE");
        assertThat(redis.opsForValue().get(lock)).isEqualTo(id);
    }

    private void shortenRemainingLifetime(String id) {
        redis.expire(lock, Duration.ofSeconds(10));
        redis.expire("job:" + id, Duration.ofSeconds(10));
    }

    private void assertRenewed(String id) {
        assertThat(redis.getExpire(lock)).isBetween(590L, 600L);
        assertThat(redis.getExpire("job:" + id)).isBetween(590L, 600L);
    }

    @Test
    void failureAllowsImmediateRetry() {
        String id = store.submit(puuid).jobId();
        store.markProcessing(id);
        store.markFailed(id);
        assertThat(store.find(id).status()).isEqualTo("FAILED");
        assertThat(redis.hasKey(lock)).isFalse();
        assertThat(store.submit(puuid).jobId()).isNotEqualTo(id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateUpdatesCannotTouchNewOwner(boolean success) {
        String old = store.submit(puuid).jobId();
        store.markProcessing(old);
        redis.delete(lock);
        String current = store.submit(puuid).jobId();
        redis.expire(lock, Duration.ofSeconds(30));
        store.incrementDone(old);
        if (success) {
            store.markDone(old);
        } else {
            store.markFailed(old);
        }
        assertThat(redis.opsForValue().get(lock)).isEqualTo(current);
        assertThat(redis.getExpire(lock)).isBetween(25L, 30L);
        assertThat(store.find(old).done()).isZero();
        assertThat(store.find(current).status()).isEqualTo("PENDING");
    }
}
