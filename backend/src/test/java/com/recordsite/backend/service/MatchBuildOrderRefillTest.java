package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotMatchTimelineResponse;
import com.recordsite.backend.dto.RiotParticipantResponse;
import com.recordsite.backend.entity.Participant;
import com.recordsite.backend.repository.MatchRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class MatchBuildOrderRefillTest {

    @Autowired MatchService service;
    @Autowired MatchRepository matches;
    @Autowired ParticipantRepository participants;
    @MockitoBean RiotMatchClient riot;
    @MockitoBean RiotSummonerClient riotSummoner;
    @MockitoBean LeagueService league;

    final String id = "KR_" + UUID.randomUUID();

    // 타임라인 조회가 실패해 빌드 순서 없이 저장된 경기를 만든다.
    @BeforeEach
    void saveMatchWithoutBuildOrder() {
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
        when(riot.getMatchIdsByPuuid(id, 0, 20)).thenReturn(List.of(id));
        when(riot.getMatchById(id)).thenReturn(response);
        when(riot.getMatchTimelineById(id)).thenThrow(new ResourceAccessException("timeout"));
        assertThat(service.refreshMatchesByPuuid(id, RefreshProgress.NONE)).isEqualTo(1);
        assertThat(savedPlayer().getItemBuildOrder()).isNull();
    }

    @AfterEach
    void deleteMatch() {
        matches.deleteById(matches.findByMatchId(id).getId());
    }

    private Participant savedPlayer() {
        return participants.findByMatchIdForParticipantList(id).getFirst();
    }

    private static RiotMatchTimelineResponse timeline() {
        RiotMatchTimelineResponse.Event item = new RiotMatchTimelineResponse.Event();
        item.setType("ITEM_PURCHASED");
        item.setParticipantId(1);
        item.setItemId(1055);
        item.setTimestamp(8_000L);
        RiotMatchTimelineResponse.Event skill = new RiotMatchTimelineResponse.Event();
        skill.setType("SKILL_LEVEL_UP");
        skill.setParticipantId(1);
        skill.setSkillSlot(1);
        RiotMatchTimelineResponse.Frame frame = new RiotMatchTimelineResponse.Frame();
        frame.setEvents(List.of(item, skill));
        RiotMatchTimelineResponse timeline = new RiotMatchTimelineResponse();
        timeline.setInfo(new RiotMatchTimelineResponse.Info());
        timeline.getInfo().setFrames(List.of(frame));
        return timeline;
    }

    @Test
    @DisplayName("빌드 순서가 빈 경기는 다음 갱신 때 채우고, 채운 뒤에는 다시 요청하지 않는다")
    void refillsMissingBuildOrderOnce() {
        doReturn(timeline()).when(riot).getMatchTimelineById(id);
        int[] progress = new int[2];

        int newCount = service.refreshMatchesByPuuid(id, new RefreshProgress() {
            @Override public void onTotal(int total) { progress[0] = total; }
            @Override public void onMatchDone() { progress[1]++; }
        });
        service.refreshMatchesByPuuid(id, RefreshProgress.NONE);

        assertThat(savedPlayer().getItemBuildOrder()).isEqualTo("1055:8");
        assertThat(savedPlayer().getSkillBuildOrder()).isEqualTo("Q");
        assertThat(newCount).isZero();
        assertThat(progress).containsExactly(1, 1);
        verify(riot, times(2)).getMatchTimelineById(id); // 최초 저장 1번 + 채우기 1번
        verify(riot, times(1)).getMatchById(id);
    }

    @Test
    @DisplayName("빌드 순서를 다시 받지 못해도 전적 갱신은 끝까지 진행한다")
    void refreshCompletesWhenRefillFails() {
        service.refreshMatchesByPuuid(id, RefreshProgress.NONE);

        verify(riot, times(2)).getMatchTimelineById(id);
        verify(league, times(2)).updateAndSaveLeague(id);
        assertThat(savedPlayer().getItemBuildOrder()).isNull();
    }
}
