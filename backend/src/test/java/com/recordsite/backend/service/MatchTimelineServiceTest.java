package com.recordsite.backend.service;

import com.recordsite.backend.dto.MatchTimelineDto;
import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotParticipantResponse;
import com.recordsite.backend.repository.MatchRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest
class MatchTimelineServiceTest {

    @Autowired MatchTimelineService service;
    @Autowired MatchSaveHelper helper;
    @Autowired MatchRepository matches;
    @Autowired HikariDataSource pool;
    @MockitoBean RiotMatchClient riot;

    final String id = "KR_" + UUID.randomUUID();

    @BeforeEach
    void saveMatch() {
        RiotParticipantResponse player = new RiotParticipantResponse();
        player.setParticipantId(1);
        player.setPuuid(id);
        player.setRiotIdGameName("test");
        player.setTotalDamageDealt(0L);
        player.setTotalDamageDealtToChampions(0L);
        player.setTotalDamageTaken(0L);
        RiotMatchResponse response = new RiotMatchResponse();
        response.setMetadata(new RiotMatchResponse.Metadata());
        response.getMetadata().setMatchId(id);
        response.setInfo(new RiotMatchResponse.Info());
        response.getInfo().setParticipants(List.of(player));
        when(riot.getMatchById(id)).thenReturn(response);
        helper.saveMatchWithParticipants(id, id);
    }

    @AfterEach
    void deleteMatch() {
        matches.deleteById(matches.findByMatchId(id).getId());
    }

    @Test
    @DisplayName("타임라인을 열 때 Riot 응답을 기다리는 동안 DB 커넥션을 잡지 않는다")
    void releasesConnectionWhileWaitingForRiot() {
        int[] activeDuringCall = {-1};
        when(riot.getMatchTimelineById(id)).thenAnswer(call -> {
            activeDuringCall[0] = pool.getHikariPoolMXBean().getActiveConnections();
            return null;
        });

        MatchTimelineDto timeline = service.getTimeline(id);

        assertThat(activeDuringCall[0]).isZero();
        assertThat(timeline.participants()).extracting(MatchTimelineDto.Roster::gameName).containsExactly("test");
    }
}
