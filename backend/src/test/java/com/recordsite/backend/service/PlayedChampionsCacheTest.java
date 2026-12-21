package com.recordsite.backend.service;

import com.recordsite.backend.config.CacheConfig;
import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotParticipantResponse;
import com.recordsite.backend.entity.QueueType;
import com.recordsite.backend.repository.MatchRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

// 첫 검색에서 캐시된 빈 통계가 전적 갱신 뒤에도 남는지 실제 Redis·MySQL 로 본다.
@SpringBootTest(properties = "spring.data.redis.database=15")
class PlayedChampionsCacheTest {

    @Autowired MatchService service;
    @Autowired ChampionStatService stats;
    @Autowired MatchRepository matches;
    @Autowired StringRedisTemplate redis;
    @MockitoBean RefreshJobWorker worker; // 15번 DB 의 큐를 쓰는 다른 테스트와 겹치지 않게 한다
    @MockitoBean RiotMatchClient riot;
    @MockitoBean RiotSummonerClient riotSummoner;
    @MockitoBean LeagueService league;

    final String puuid = UUID.randomUUID().toString();
    final String other = UUID.randomUUID().toString();
    final String matchId = "KR_" + puuid;

    @BeforeEach
    void cacheEmptyStats() {
        when(riot.getMatchIdsByPuuid(puuid, 0, 20)).thenReturn(List.of(matchId));
        when(riot.getMatchById(matchId)).thenReturn(soloMatch());
        for (QueueType queue : new QueueType[]{null, QueueType.SOLO, QueueType.FLEX}) {
            assertThat(stats.getPlayedChampions(puuid, queue)).isEmpty();
            assertThat(redis.hasKey(key(puuid, queue))).isTrue();
        }
        stats.getPlayedChampions(other, null);
    }

    @AfterEach
    void cleanup() {
        matches.deleteById(matches.findByMatchId(matchId).getId());
        for (QueueType queue : new QueueType[]{null, QueueType.SOLO, QueueType.FLEX}) {
            redis.delete(key(puuid, queue));
        }
        redis.delete(key(other, null));
    }

    @Test
    @DisplayName("갱신이 끝나면 그 소환사의 통계만 새로 집계한다")
    void refreshEvictsAllQueues() {
        service.refreshMatchesByPuuid(puuid, RefreshProgress.NONE);

        for (QueueType queue : new QueueType[]{null, QueueType.SOLO, QueueType.FLEX}) {
            assertThat(redis.hasKey(key(puuid, queue))).as("캐시 %s", queue).isFalse();
        }
        assertThat(redis.hasKey(key(other, null))).isTrue();
        assertThat(stats.getPlayedChampions(puuid, null)).hasSize(1);
        assertThat(stats.getPlayedChampions(puuid, QueueType.SOLO)).hasSize(1);
    }

    @Test
    @DisplayName("매치를 저장한 뒤 랭크 조회가 실패해도 통계를 새로 집계한다")
    void rankFailureStillEvicts() {
        doThrow(new ResourceAccessException("timeout")).when(league).updateAndSaveLeague(puuid);

        assertThatThrownBy(() -> service.refreshMatchesByPuuid(puuid, RefreshProgress.NONE))
                .isInstanceOf(ResourceAccessException.class);

        assertThat(stats.getPlayedChampions(puuid, null)).hasSize(1);
    }

    private static String key(String puuid, QueueType queue) {
        return CacheConfig.PLAYED_CHAMPIONS + "::" + puuid + ":" + (queue == null ? "ALL" : queue);
    }

    private RiotMatchResponse soloMatch() {
        RiotParticipantResponse player = new RiotParticipantResponse();
        player.setParticipantId(1);
        player.setPuuid(puuid);
        player.setRiotIdGameName("test");
        player.setChampionId(777);
        player.setChampionName("Yone");
        player.setTotalDamageDealt(0L);
        player.setTotalDamageDealtToChampions(0L);
        player.setTotalDamageTaken(0L);
        RiotMatchResponse response = new RiotMatchResponse();
        response.setMetadata(new RiotMatchResponse.Metadata());
        response.getMetadata().setMatchId(matchId);
        response.setInfo(new RiotMatchResponse.Info());
        response.getInfo().setQueueId(QueueType.SOLO.queueId());
        response.getInfo().setParticipants(List.of(player));
        return response;
    }
}
