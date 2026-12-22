package com.recordsite.backend.service;

import java.util.ArrayList;
import org.springframework.data.domain.PageRequest;
import org.junit.jupiter.api.DisplayName;
import com.recordsite.backend.dto.RiotMatchTimelineResponse;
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
    @Autowired ParticipantService participantService;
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

    @Test
    @DisplayName("구매가 110번인 경기도 구매 순서를 자르지 않고 저장한다")
    void savesLongItemBuildOrder() {
        when(riot.getMatchTimelineById(id)).thenReturn(timeline(110, 18));

        assertThat(helper.saveMatchWithParticipants(id, id)).isTrue();

        String saved = participants.findByMatchIdForParticipantList(id).getFirst().getItemBuildOrder();
        assertThat(saved.length()).isGreaterThan(1024);
        assertThat(saved.split(",")).hasSize(110).startsWith("223006:1000").endsWith("223006:1109");
    }

    @Test
    @DisplayName("빌드 순서가 컬럼보다 길어도 매치는 저장하고 구매 기록은 항목 단위로 자른다")
    void truncatesBuildOrderBeyondColumn() {
        when(riot.getMatchTimelineById(id)).thenReturn(timeline(2_000, 40));

        assertThat(helper.saveMatchWithParticipants(id, id)).isTrue();

        var saved = participants.findByMatchIdForParticipantList(id).getFirst();
        assertThat(saved.getItemBuildOrder().length()).isBetween(8_000, 8_192);
        assertThat(saved.getItemBuildOrder().split(",")).allMatch(entry -> entry.matches("223006:\\d{4}"));
        assertThat(saved.getSkillBuildOrder()).isEqualTo("Q".repeat(32));
    }

    @Test
    @DisplayName("이름이 없는 참가자가 있어도 매치를 저장하고 조회 응답에는 빈 이름을 준다")
    void savesParticipantWithoutName() {
        var player = response.getInfo().getParticipants().getFirst();
        player.setRiotIdGameName(null);
        player.setRiotIdTagline(null);

        assertThat(helper.saveMatchWithParticipants(id, id)).isTrue();

        assertThat(participantService.findParticipantSummaryListByMatchId(id).getFirst().getGameName()).isEmpty();
        var record = participantService.findMatchRecordByPuuid(id, PageRequest.of(0, 20)).getContent().getFirst();
        assertThat(record.getParticipantSummaryDtos().getFirst().getGameName()).isEmpty();
    }

    private static RiotMatchTimelineResponse timeline(int purchases, int skillUps) {
        List<RiotMatchTimelineResponse.Event> events = new ArrayList<>();
        for (int i = 0; i < purchases; i++) {
            RiotMatchTimelineResponse.Event item = new RiotMatchTimelineResponse.Event();
            item.setType("ITEM_PURCHASED");
            item.setParticipantId(1);
            item.setItemId(223006); // 아레나 아이템은 id 가 6자리다
            item.setTimestamp((1_000L + i) * 1_000);
            events.add(item);
        }
        for (int i = 0; i < skillUps; i++) {
            RiotMatchTimelineResponse.Event skill = new RiotMatchTimelineResponse.Event();
            skill.setType("SKILL_LEVEL_UP");
            skill.setParticipantId(1);
            skill.setSkillSlot(1);
            events.add(skill);
        }
        RiotMatchTimelineResponse.Frame frame = new RiotMatchTimelineResponse.Frame();
        frame.setEvents(events);
        RiotMatchTimelineResponse timeline = new RiotMatchTimelineResponse();
        timeline.setInfo(new RiotMatchTimelineResponse.Info());
        timeline.getInfo().setFrames(List.of(frame));
        return timeline;
    }
}
