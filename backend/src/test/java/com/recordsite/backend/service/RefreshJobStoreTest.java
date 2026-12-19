package com.recordsite.backend.service;

import com.recordsite.backend.dto.RefreshJobDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
        store = new RefreshJobStore(redis, 120, 600);
    }

    @AfterEach
    void cleanup() {
        if (store == null) {
            return;
        }
        String owner = redis.opsForValue().get(lock);
        if (owner != null && puuid.equals(store.puuidOf(owner))) {
            redis.delete("job:" + owner);
        }
        for (String id : redis.opsForList().range(QUEUE_KEY, 0, -1)) {
            if (id.equals(owner) || puuid.equals(store.puuidOf(id))) {
                redis.opsForList().remove(QUEUE_KEY, 1, id);
                redis.delete("job:" + id);
            }
        }
        redis.delete(lock);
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
}
