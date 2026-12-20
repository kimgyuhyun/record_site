package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotParticipantResponse;
import com.recordsite.backend.repository.MatchRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
class MatchSaveHelperTest {
    @Autowired MatchSaveHelper helper;
    @Autowired HikariDataSource pool;
    @Autowired MatchRepository matches;
    @Autowired ParticipantRepository participants;
    @MockitoBean RiotMatchClient riot;

    final String id = "KR_" + UUID.randomUUID();
    final RiotMatchResponse response = new RiotMatchResponse();

    @BeforeEach
    void prepare() {
        response.setMetadata(new RiotMatchResponse.Metadata());
        response.getMetadata().setMatchId(id);
        response.setInfo(new RiotMatchResponse.Info());
        RiotParticipantResponse player = new RiotParticipantResponse();
        player.setParticipantId(1);
        player.setPuuid(id);
        player.setRiotIdGameName("test");
        player.setTotalDamageDealt(0L);
        player.setTotalDamageDealtToChampions(0L);
        player.setTotalDamageTaken(0L);
        response.getInfo().setParticipants(List.of(player));
        when(riot.getMatchById(id)).thenReturn(response);
    }

    @AfterEach
    void cleanup() {
        var match = matches.findByMatchId(id);
        if (match != null) {
            matches.deleteById(match.getId());
        }
    }

    @Test
    void bothRequestsReleaseConnection() {
        when(riot.getMatchById(id)).thenAnswer(call -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            return response;
        });
        when(riot.getMatchTimelineById(id)).thenAnswer(call -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            throw new ResourceAccessException("timeout");
        });
        helper.saveMatchWithParticipants(id, id);
        verify(riot).getMatchTimelineById(id);
        assertThat(participants.findByMatchIdForParticipantList(id)).hasSize(1);
    }

    @Test
    void savedMatchSkipsRiot() {
        helper.saveMatchWithParticipants(id, id);
        clearInvocations(riot);
        helper.saveMatchWithParticipants(id, id);
        verifyNoInteractions(riot);
    }

    @Test
    void duplicateSlotRollsBackWholeMatch() {
        var player = response.getInfo().getParticipants().getFirst();
        response.getInfo().setParticipants(List.of(player, player));
        assertThatThrownBy(() -> helper.saveMatchWithParticipants(id, id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(matches.findByMatchId(id)).isNull();
        assertThat(participants.findByMatchIdForParticipantList(id)).isEmpty();
    }

    @Test
    void concurrentCollection() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        when(riot.getMatchById(id)).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            return response;
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> helper.saveMatchWithParticipants(id, id));
            var second = executor.submit(() -> helper.saveMatchWithParticipants(id, id));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(participants.findByMatchIdForParticipantList(id)).hasSize(1);
    }
}
