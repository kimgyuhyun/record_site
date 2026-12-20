package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotParticipantResponse;
import com.recordsite.backend.dto.RiotSummonerResponse;
import com.recordsite.backend.entity.Match;
import com.recordsite.backend.entity.Participant;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.repository.MatchRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import com.recordsite.backend.repository.SummonerRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
class StalePuuidHealerTest {
    @Autowired StalePuuidHealer healer;
    @Autowired HikariDataSource pool;
    @Autowired MatchRepository matches;
    @Autowired ParticipantRepository participants;
    @MockitoSpyBean SummonerRepository summoners;
    @MockitoBean RiotSummonerClient accounts;
    @MockitoBean RiotMatchClient riot;

    final String old = UUID.randomUUID().toString();
    final String next = UUID.randomUUID().toString();
    final String matchId = "KR_" + old;
    final RiotParticipantResponse slot = new RiotParticipantResponse();
    final RiotMatchResponse response = new RiotMatchResponse();
    Summoner owner;
    Match match;
    Participant player;

    @BeforeEach
    void prepare() {
        owner = summoners.save(Summoner.builder().puuid(old).name(old).tagLine("KR").build());
        match = matches.save(Match.builder().matchId(matchId).build());
        player = participants.save(Participant.builder().match(match).participantId(3).puuid(old)
                .gameName(old).totalDamageDealt(0L).totalDamageTaken(0L).totalDamageDealtToChampions(0L)
                .statPerkDefense(0).statPerkFlex(0).statPerkOffense(0).build());
        RiotSummonerResponse account = new RiotSummonerResponse();
        account.setPuuid(next);
        when(accounts.getSummonerByRiotId(old, "KR")).thenReturn(account);
        slot.setParticipantId(3);
        slot.setPuuid(next);
        response.setMetadata(new RiotMatchResponse.Metadata());
        response.getMetadata().setMatchId(matchId);
        response.setInfo(new RiotMatchResponse.Info());
        response.getInfo().setParticipants(List.of(slot));
        when(riot.getMatchById(matchId)).thenReturn(response);
    }

    @AfterEach
    void cleanup() {
        participants.deleteById(player.getId());
        matches.deleteById(match.getId());
        summoners.deleteById(owner.getId());
    }

    void assertStored(String puuid) {
        assertThat(summoners.findById(owner.getId()).orElseThrow().getPuuid()).isEqualTo(puuid);
        assertThat(participants.findById(player.getId()).orElseThrow().getPuuid()).isEqualTo(puuid);
    }

    @Test
    void reusedNameOrMissingSlotCannotMoveHistory() {
        slot.setPuuid("different");
        assertThat(healer.heal(old)).isNull();
        slot.setPuuid(next);
        slot.setParticipantId(4);
        assertThat(healer.heal(old)).isNull();
        slot.setParticipantId(3);
        response.getMetadata().setMatchId("other");
        assertThat(healer.heal(old)).isNull();
        assertStored(old);
    }

    @Test
    void noEvidence() {
        participants.deleteById(player.getId());
        assertThat(healer.heal(old)).isNull();
        assertThat(summoners.findBypuuid(old)).isNotNull();
    }

    @Test
    void failedLookup() {
        when(riot.getMatchById(matchId)).thenThrow(new ResourceAccessException("timeout"));
        assertThatThrownBy(() -> healer.heal(old)).isInstanceOf(ResourceAccessException.class);
        assertStored(old);
    }

    @Test
    void existingTarget() {
        Summoner target = summoners.save(Summoner.builder().puuid(next).name(next).tagLine("KR").build());
        try {
            assertThat(healer.heal(old)).isNull();
            assertStored(old);
        } finally {
            summoners.deleteById(target.getId());
        }
    }

    @Test
    void changedSlot() {
        when(riot.getMatchById(matchId)).thenAnswer(call -> {
            player.setParticipantId(5);
            participants.save(player);
            return response;
        });
        assertThat(healer.heal(old)).isNull();
        assertStored(old);
    }

    @Test
    void rollback() {
        doThrow(new RuntimeException("write failed")).when(summoners).repointPuuid(old, next);
        assertThatThrownBy(() -> healer.heal(old)).hasMessage("write failed");
        assertStored(old);
    }

    @Test
    void verifiedWithoutConnection() {
        doAnswer(call -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            RiotSummonerResponse account = new RiotSummonerResponse();
            account.setPuuid(next);
            return account;
        }).when(accounts).getSummonerByRiotId(old, "KR");
        when(riot.getMatchById(matchId)).thenAnswer(call -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            return response;
        });
        assertThat(healer.heal(old)).isEqualTo(next);
        verify(riot).getMatchById(matchId);
        assertStored(next);
    }

    @Test
    void concurrentHealingMovesOnlyOnce() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        when(riot.getMatchById(matchId)).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            return response;
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> healer.heal(old));
            var second = executor.submit(() -> healer.heal(old));
            assertThat(new String[]{first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)})
                    .containsExactlyInAnyOrder(next, null);
        }
        assertStored(next);
    }
}
