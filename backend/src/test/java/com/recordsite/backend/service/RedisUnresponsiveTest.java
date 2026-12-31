package com.recordsite.backend.service;

import com.recordsite.backend.config.CacheConfig;
import com.recordsite.backend.dto.ChampionPositionAggregate;
import com.recordsite.backend.exception.RefreshQueueUnavailableException;
import com.recordsite.backend.repository.MatchBanRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

// TCP 연결은 되지만 응답이 없는 Redis. 연결 거부와 달리 타임아웃이 있어야만 끝난다.
@DataRedisTest
@Import({CacheConfig.class, ChampionStatService.class, RefreshJobStore.class, TipPasswordAttemptLimiter.class})
class RedisUnresponsiveTest {

    // accept 하지 않아도 OS 가 backlog 만큼 연결을 받아 두므로, 접속만 되고 응답은 오지 않는다.
    private static final ServerSocket SILENT = openSilentServer();

    // 조회와 적재가 각각 명령 타임아웃(2초)까지 기다리는 경우에 여유를 더한 값
    private static final Duration FALLBACK_LIMIT = Duration.ofSeconds(8);
    private static final Duration REQUEST_LIMIT = Duration.ofSeconds(4);

    @Autowired ChampionStatService stats;
    @Autowired RefreshJobStore store;
    @Autowired TipPasswordAttemptLimiter tipPasswordAttempts;
    @MockitoBean ParticipantRepository participants;
    @MockitoBean MatchBanRepository matchBans;

    @DynamicPropertySource
    static void useSilentServer(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", SILENT::getLocalPort);
    }

    @AfterAll
    static void closeSilentServer() throws IOException {
        SILENT.close();
    }

    @Test
    @DisplayName("소환사 통계 조회는 몇 초 안에 DB 로 폴백한다")
    void playedChampionsFallsBack() {
        when(participants.aggregatePlayedChampions("puuid-1", null)).thenReturn(List.of());

        assertTimeoutPreemptively(FALLBACK_LIMIT, () -> stats.getPlayedChampions("puuid-1", null));
    }

    @Test
    @DisplayName("한 번만 집계하는 티어 리스트도 몇 초 안에 DB 로 폴백한다")
    void tierListFallsBack() {
        when(participants.aggregateChampionStatsByPosition(any()))
                .thenReturn(List.of(new ChampionPositionAggregate(777, "Yone", "MIDDLE", 10L, 6L)));

        assertThat(assertTimeoutPreemptively(FALLBACK_LIMIT, () -> stats.getChampionTierList(null))).hasSize(1);
    }

    @Test
    @DisplayName("갱신 요청과 상태 조회는 빠르게 큐 사용 불가 예외로 끝난다")
    void refreshRequestsFailFast() {
        assertTimeoutPreemptively(REQUEST_LIMIT, () -> assertThatThrownBy(() -> store.submit("puuid-1"))
                .isInstanceOf(RefreshQueueUnavailableException.class));
        assertTimeoutPreemptively(REQUEST_LIMIT, () -> assertThatThrownBy(() -> store.find("job-1"))
                .isInstanceOf(RefreshQueueUnavailableException.class));
    }

    @Test
    @DisplayName("팁 비밀번호 확인은 횟수를 세지 못해도 몇 초 안에 결과를 준다")
    void tipPasswordCheckPasses() {
        assertThat(assertTimeoutPreemptively(REQUEST_LIMIT,
                () -> tipPasswordAttempts.matches(1L, "actor-key", () -> true))).isTrue();
    }

    private static ServerSocket openSilentServer() {
        try {
            return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
