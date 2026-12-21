package com.recordsite.backend.service;

import com.recordsite.backend.config.CacheConfig;
import com.recordsite.backend.dto.ChampionPositionAggregate;
import com.recordsite.backend.repository.MatchBanRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 1번 포트에는 Redis 가 없다. 락을 쓰는 조회도 Redis 장애 때 DB 로 폴백하는지 본다.
@DataRedisTest(properties = {"spring.data.redis.host=127.0.0.1", "spring.data.redis.port=1"})
@Import({CacheConfig.class, ChampionStatService.class})
class ChampionTierListRedisDownTest {

    @Autowired ChampionStatService service;
    @MockitoBean ParticipantRepository participantRepository;
    @MockitoBean MatchBanRepository matchBanRepository;

    @Test
    @DisplayName("Redis 에 연결할 수 없으면 매번 DB 를 집계해 응답한다")
    void fallsBackToDatabase() {
        when(participantRepository.aggregateChampionStatsByPosition(any()))
                .thenReturn(List.of(new ChampionPositionAggregate(777, "Yone", "MIDDLE", 10L, 6L)));

        assertThat(service.getChampionTierList(null)).hasSize(1);
        assertThat(service.getChampionTierList(null)).hasSize(1);

        verify(participantRepository, times(2)).aggregateChampionStatsByPosition(null);
    }

    @Test
    @DisplayName("Redis 에 연결할 수 없어도 통계 캐시 삭제는 예외를 던지지 않는다")
    void evictionFailureIsIgnored() {
        assertThatCode(() -> service.evictPlayedChampions("puuid-1")).doesNotThrowAnyException();
    }
}
