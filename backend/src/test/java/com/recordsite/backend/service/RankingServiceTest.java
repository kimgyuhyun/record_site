package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotAccountResponse;
import com.recordsite.backend.dto.RiotLeagueListResponse;
import com.recordsite.backend.entity.ApexTier;
import com.recordsite.backend.entity.LadderEntry;
import com.recordsite.backend.entity.QueueType;
import com.recordsite.backend.repository.LadderEntryRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RankingServiceTest {

    // "A"~"X" 는 hashCode 가 연속이라 24개 묶음에 하나씩 들어간다. 그래서 실행 시각과 무관하게 항상 한 명만 재확인 대상이다.
    private static final List<String> PUUIDS =
            IntStream.range(0, 24).mapToObj(i -> String.valueOf((char) ('A' + i))).toList();

    @Mock RiotLeagueClient riotLeagueClient;
    @Mock RiotSummonerClient riotSummonerClient;
    @Mock LadderEntryRepository ladderEntryRepository;
    @Mock ParticipantRepository participantRepository;
    @Mock LadderSnapshotWriter ladderSnapshotWriter;
    @InjectMocks RankingService rankingService;
    @Captor ArgumentCaptor<List<LadderEntry>> saved;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(rankingService, "enabled", true);
        ReflectionTestUtils.setField(rankingService, "topN", 300);

        RiotLeagueListResponse league = new RiotLeagueListResponse();
        league.setEntries(PUUIDS.stream().map(puuid -> {
            RiotLeagueListResponse.Entry entry = new RiotLeagueListResponse.Entry();
            entry.setPuuid(puuid);
            return entry;
        }).toList());
        when(riotLeagueClient.getApexLeague(ApexTier.CHALLENGER, "RANKED_SOLO_5x5")).thenReturn(league);
    }

    private void savedNames(List<String> puuids) {
        when(ladderEntryRepository.findByQueueType(QueueType.SOLO)).thenReturn(puuids.stream()
                .map(puuid -> LadderEntry.of(QueueType.SOLO, ApexTier.CHALLENGER, 1, puuid, "old", "KR1", 0, 0, 0))
                .toList());
    }

    private List<String> namesAfterRefresh() {
        rankingService.refreshApexLadders();
        verify(ladderSnapshotWriter).replaceSnapshot(eq(QueueType.SOLO), saved.capture());
        return saved.getValue().stream().map(LadderEntry::getGameName).toList();
    }

    private static RiotAccountResponse account(String name) {
        RiotAccountResponse account = new RiotAccountResponse();
        account.setGameName(name);
        account.setTagLine("KR1");
        return account;
    }

    @Test
    @DisplayName("이미 이름을 아는 랭커도 24분의 1씩 다시 확인해 바뀐 이름을 반영한다")
    void rechecksOneSlotOfKnownNames() {
        savedNames(PUUIDS);
        when(riotSummonerClient.getAccountByPuuid(anyString())).thenReturn(account("new"));

        List<String> names = namesAfterRefresh();

        verify(riotSummonerClient, times(1)).getAccountByPuuid(anyString());
        assertThat(names).hasSize(24).containsOnlyOnce("new").contains("old");
    }

    @Test
    @DisplayName("이름을 다시 확인하다 실패하면 기존 이름을 유지한다")
    void keepsKnownNameWhenRecheckFails() {
        savedNames(PUUIDS);
        when(riotSummonerClient.getAccountByPuuid(anyString())).thenThrow(new ResourceAccessException("timeout"));

        assertThat(namesAfterRefresh()).hasSize(24).containsOnly("old");
        verify(riotSummonerClient, times(1)).getAccountByPuuid(anyString());
    }

    @Test
    @DisplayName("이름을 모르는 신규 진입자는 묶음과 상관없이 바로 조회한다")
    void resolvesNewEntrantsImmediately() {
        savedNames(List.of());
        when(riotSummonerClient.getAccountByPuuid(anyString())).thenReturn(account("new"));

        assertThat(namesAfterRefresh()).hasSize(24).containsOnly("new");
    }
}
