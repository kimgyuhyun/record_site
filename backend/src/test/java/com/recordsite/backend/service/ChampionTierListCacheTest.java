package com.recordsite.backend.service;

import com.recordsite.backend.config.CacheConfig;
import com.recordsite.backend.dto.ChampionPositionAggregate;
import com.recordsite.backend.dto.ChampionTierRowDto;
import com.recordsite.backend.entity.QueueType;
import com.recordsite.backend.repository.MatchBanRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 캐시가 빈 순간의 동시 요청을 실제 Redis 로 확인한다. 다른 데이터와 섞이지 않게 15번 DB 를 쓴다.
@DataRedisTest(properties = "spring.data.redis.database=15")
@Import({CacheConfig.class, ChampionStatService.class})
class ChampionTierListCacheTest {

    private static final String ALL_KEY = CacheConfig.CHAMPION_TIER_LIST + "::ALL";
    private static final String SOLO_KEY = CacheConfig.CHAMPION_TIER_LIST + "::" + QueueType.SOLO;

    @Autowired StringRedisTemplate redis;
    @Autowired ChampionStatService service;
    @MockitoBean ParticipantRepository participantRepository;
    @MockitoBean MatchBanRepository matchBanRepository;

    @BeforeEach
    @AfterEach
    void clearTierListCache() {
        redis.delete(List.of(ALL_KEY, SOLO_KEY));
    }

    @Test
    @DisplayName("캐시가 비어 있을 때 동시에 들어온 요청은 한 번만 집계하고 같은 결과를 받는다")
    void concurrentMissesAggregateOnce() throws Exception {
        when(participantRepository.aggregateChampionStatsByPosition(any())).thenAnswer(invocation -> {
            Thread.sleep(300); // 모든 요청이 집계 도중에 도착하도록 늦춘다
            return aggregates();
        });

        int requests = 20;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<ChampionTierRowDto>>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return service.getChampionTierList(null);
                }));
            }
            start.countDown();
            List<ChampionTierRowDto> expected = results.get(0).get(10, TimeUnit.SECONDS);
            assertThat(expected).hasSize(1);
            for (Future<List<ChampionTierRowDto>> result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(expected);
            }
        }

        verify(participantRepository, times(1)).aggregateChampionStatsByPosition(null);
        verify(matchBanRepository, times(1)).aggregateBanCounts(null);
        assertThat(redis.getExpire(ALL_KEY)).isBetween(1L, 600L);
    }

    @Test
    @DisplayName("앞선 집계가 멈춰 있으면 정해진 시간만 기다리고 직접 집계한다")
    void stalledAggregationDoesNotBlockOthersForever() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(participantRepository.aggregateChampionStatsByPosition(any()))
                .thenAnswer(invocation -> {
                    firstEntered.countDown();
                    releaseFirst.await(20, TimeUnit.SECONDS);
                    return aggregates();
                })
                .thenReturn(aggregates());

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> first = pool.submit(() -> service.getChampionTierList(null));
            try {
                assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
                Future<List<ChampionTierRowDto>> second = pool.submit(() -> service.getChampionTierList(null));
                assertThat(second.get(10, TimeUnit.SECONDS)).hasSize(1);
                assertThat(first.isDone()).isFalse();
            } finally {
                releaseFirst.countDown();
            }
        }
    }

    @Test
    @DisplayName("집계가 실패하면 원래 예외를 던지고 다음 요청이 다시 집계한다")
    void failedAggregationIsNotCached() {
        when(participantRepository.aggregateChampionStatsByPosition(any()))
                .thenThrow(new IllegalStateException("db down"))
                .thenReturn(aggregates());

        assertThatThrownBy(() -> service.getChampionTierList(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("db down");
        assertThat(redis.hasKey(ALL_KEY)).isFalse();
        assertThat(service.getChampionTierList(null)).hasSize(1);
    }

    @Test
    @DisplayName("큐 타입이 다르면 서로 다른 캐시를 쓴다")
    void queueTypesAreCachedSeparately() {
        when(participantRepository.aggregateChampionStatsByPosition(any())).thenReturn(aggregates());

        service.getChampionTierList(null);
        service.getChampionTierList(QueueType.SOLO);
        service.getChampionTierList(QueueType.SOLO);

        verify(participantRepository, times(1)).aggregateChampionStatsByPosition(null);
        verify(participantRepository, times(1)).aggregateChampionStatsByPosition(QueueType.SOLO.queueId());
    }

    private static List<ChampionPositionAggregate> aggregates() {
        return List.of(new ChampionPositionAggregate(777, "Yone", "MIDDLE", 10L, 6L));
    }
}
