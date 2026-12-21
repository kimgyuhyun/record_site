package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotLeagueEntryResponse;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.repository.SummonerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

// 정상 응답에 없는 큐는 언랭이다. 솔로와 자유를 따로 비우는지 본다.
@ExtendWith(MockitoExtension.class)
class LeagueServiceTest {

    private static final String PUUID = "puuid-1";

    @Mock RiotLeagueClient riot;
    @Mock SummonerRepository summoners;

    LeagueService service;
    Summoner summoner;

    @BeforeEach
    void prepare() {
        summoner = Summoner.builder().puuid(PUUID).build();
        summoner.updateSoloRank("GOLD", "I", 10, 11, 12);
        summoner.updateFlexRank("SILVER", "II", 20, 21, 22);
        lenient().when(summoners.findBypuuid(PUUID)).thenReturn(summoner);
        service = new LeagueService(riot, new SummonerWriter(summoners));
    }

    @Test
    @DisplayName("솔로 항목이 없으면 솔로만 비우고 자유는 갱신한다")
    void missingSoloClearsOnlySolo() {
        when(riot.getLeagueEntriesByPuuid(PUUID)).thenReturn(List.of(entry("RANKED_FLEX_SR")));

        service.updateAndSaveLeague(PUUID);

        assertThat(solo()).containsOnlyNulls();
        assertThat(flex()).containsExactly("PLATINUM", "IV", 30, 31, 32);
        assertThat(summoner.getRankUpdatedAt()).isNotNull();
    }

    @Test
    @DisplayName("자유 항목이 없으면 자유만 비우고 솔로는 갱신한다")
    void missingFlexClearsOnlyFlex() {
        when(riot.getLeagueEntriesByPuuid(PUUID)).thenReturn(List.of(entry("RANKED_SOLO_5x5")));

        service.updateAndSaveLeague(PUUID);

        assertThat(solo()).containsExactly("PLATINUM", "IV", 30, 31, 32);
        assertThat(flex()).containsOnlyNulls();
    }

    @Test
    @DisplayName("빈 목록이면 솔로와 자유를 모두 비운다")
    void emptyEntriesClearBoth() {
        when(riot.getLeagueEntriesByPuuid(PUUID)).thenReturn(List.of());

        service.updateAndSaveLeague(PUUID);

        assertThat(solo()).containsOnlyNulls();
        assertThat(flex()).containsOnlyNulls();
    }

    @Test
    @DisplayName("Riot 호출이 실패하면 기존 랭크와 갱신 시각을 유지한다")
    void failedCallKeepsRank() {
        when(riot.getLeagueEntriesByPuuid(PUUID)).thenThrow(new ResourceAccessException("timeout"));

        assertThatThrownBy(() -> service.updateAndSaveLeague(PUUID)).isInstanceOf(ResourceAccessException.class);

        assertThat(solo()).containsExactly("GOLD", "I", 10, 11, 12);
        assertThat(flex()).containsExactly("SILVER", "II", 20, 21, 22);
        assertThat(summoner.getRankUpdatedAt()).isNull();
    }

    private Object[] solo() {
        return new Object[]{summoner.getSoloTier(), summoner.getSoloRank(), summoner.getSoloLp(),
                summoner.getSoloWins(), summoner.getSoloLosses()};
    }

    private Object[] flex() {
        return new Object[]{summoner.getFlexTier(), summoner.getFlexRank(), summoner.getFlexLp(),
                summoner.getFlexWins(), summoner.getFlexLosses()};
    }

    private static RiotLeagueEntryResponse entry(String queueType) {
        RiotLeagueEntryResponse entry = new RiotLeagueEntryResponse();
        entry.setQueueType(queueType);
        entry.setTier("PLATINUM");
        entry.setRank("IV");
        entry.setLeaguePoints(30);
        entry.setWins(31);
        entry.setLosses(32);
        return entry;
    }
}
