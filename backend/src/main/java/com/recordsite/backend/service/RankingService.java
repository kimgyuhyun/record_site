package com.recordsite.backend.service;

import com.recordsite.backend.dto.ChampionPickCount;
import com.recordsite.backend.dto.RankingRowDto;
import com.recordsite.backend.dto.RiotAccountResponse;
import com.recordsite.backend.dto.RiotLeagueListResponse;
import com.recordsite.backend.entity.ApexTier;
import com.recordsite.backend.entity.LadderEntry;
import com.recordsite.backend.entity.QueueType;
import com.recordsite.backend.repository.LadderEntryRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 상위 티어 사다리 랭킹 — 주기적으로 League-V4 를 호출해 스냅샷을 갱신하고, 조회는 DB에서 한다.
 *
 * League-V4 는 이름(gameName#tagLine)을 주지 않으므로 account-v1 으로 해소해 비정규화 저장한다.
 * 매 갱신마다 기존 행의 이름을 캐시로 캐리오버해 신규 진입자와 이번 시각에 재확인할 묶음만 조회하므로,
 * 호출량이 사다리 변동분과 전체의 1/24 로 한정된다.
 * 모든 호출은 공유 레이트리밋을 통과해 dev-key 한도를 넘지 않는다(백그라운드로 천천히 채워짐).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RankingService {

    private static final String SOLO_QUEUE = "RANKED_SOLO_5x5";
    private static final String FLEX_QUEUE = "RANKED_FLEX_SR";

    // 이미 아는 이름도 바뀔 수 있어 다시 확인한다. 한꺼번에 하면 Riot 공유 예산을 다 써서 사용자 요청이
    // 막히므로, puuid 를 24묶음으로 나눠 매 시각 한 묶음만 확인한다(한 사람당 하루 한 번꼴).
    private static final int NAME_RECHECK_SLOTS = 24;

    private final RiotLeagueClient riotLeagueClient;
    private final RiotSummonerClient riotSummonerClient;
    private final LadderEntryRepository ladderEntryRepository;
    private final ParticipantRepository participantRepository;
    private final LadderSnapshotWriter ladderSnapshotWriter;

    @Value("${riot.ranking.enabled:true}")
    private boolean enabled;

    @Value("${riot.ranking.top-n:300}")
    private int topN;

    @Value("${riot.ranking.most-champion-count:7}")
    private int mostChampionCount;

    // ──────────────────────────────────────────
    // 주기 갱신 (실시간 아님 — 기본 1시간마다 스냅샷 교체)
    // ──────────────────────────────────────────
    @Scheduled(
            fixedDelayString = "${riot.ranking.refresh-interval-ms:3600000}",
            initialDelayString = "${riot.ranking.initial-delay-ms:60000}")
    public void refreshApexLadders() {
        if (!enabled) {
            return;
        }
        // 솔로/자유를 각각 독립적으로 갱신해, 한쪽 실패가 다른 쪽 갱신을 막지 않게 한다.
        refreshLadderSafely(QueueType.SOLO, SOLO_QUEUE);
        refreshLadderSafely(QueueType.FLEX, FLEX_QUEUE);
    }

    private void refreshLadderSafely(QueueType queueType, String riotQueue) {
        try {
            refreshLadder(queueType, riotQueue);
        } catch (Exception e) {
            log.warn("랭킹 갱신 실패: queue={}, error={}", queueType, e.getMessage());
        }
    }

    private void refreshLadder(QueueType queueType, String riotQueue) {
        // 1. 챌린저/그랜드마스터/마스터 리그를 모아 평탄화
        List<RankedRow> rows = new ArrayList<>();
        for (ApexTier tier : ApexTier.values()) {
            RiotLeagueListResponse league = riotLeagueClient.getApexLeague(tier, riotQueue);
            if (league == null) {
                continue;
            }
            for (RiotLeagueListResponse.Entry e : league.safeEntries()) {
                rows.add(new RankedRow(tier, e.getPuuid(), e.getLeaguePoints(), e.getWins(), e.getLosses()));
            }
        }

        // 2. 사다리 정렬(티어 순서 → LP 내림차순) 후 상위 topN
        rows.sort(Comparator
                .comparingInt((RankedRow r) -> r.tier().order())
                .thenComparing(Comparator.comparingInt(RankedRow::leaguePoints).reversed()));
        List<RankedRow> top = rows.stream().limit(topN).toList();

        // 3. 기존 이름 캐시(puuid→[name,tag]) — 신규 진입자와 재확인 묶음만 account-v1 조회
        Map<String, String[]> nameCache = new HashMap<>();
        for (LadderEntry existing : ladderEntryRepository.findByQueueType(queueType)) {
            if (existing.getGameName() != null) {
                nameCache.put(existing.getPuuid(), new String[]{existing.getGameName(), existing.getTagLine()});
            }
        }

        // 4. 이름 해소하며 LadderEntry 생성
        int recheckSlot = LocalTime.now().getHour();
        List<LadderEntry> entries = new ArrayList<>(top.size());
        int rankPosition = 1;
        for (RankedRow r : top) {
            String[] name = resolveName(r.puuid(), nameCache, recheckSlot);
            entries.add(LadderEntry.of(
                    queueType, r.tier(), rankPosition++, r.puuid(),
                    name == null ? null : name[0],
                    name == null ? null : name[1],
                    r.leaguePoints(), r.wins(), r.losses()));
        }

        // 5. 해당 큐 스냅샷 원자적 교체 (트랜잭션 전담 빈 — 스케줄러 스레드엔 트랜잭션이 없어 명시 필요)
        ladderSnapshotWriter.replaceSnapshot(queueType, entries);
        log.info("랭킹 갱신 완료: queue={}, {}명", queueType, entries.size());
    }

    // 캐시에 있고 재확인 차례가 아니면 재사용, 그 외에는 account-v1 으로 해소.
    // 실패하면 기존 이름을 유지하고, 기존 이름도 없으면 null(이름 미표시).
    private String[] resolveName(String puuid, Map<String, String[]> nameCache, int recheckSlot) {
        if (puuid == null) {
            return null;
        }
        String[] cached = nameCache.get(puuid);
        boolean recheck = Math.floorMod(puuid.hashCode(), NAME_RECHECK_SLOTS) == recheckSlot;
        if (cached != null && !recheck) {
            return cached;
        }
        try {
            RiotAccountResponse account = riotSummonerClient.getAccountByPuuid(puuid);
            if (account == null || account.getGameName() == null) {
                return cached;
            }
            String[] resolved = {account.getGameName(), account.getTagLine()};
            nameCache.put(puuid, resolved);
            return resolved;
        } catch (Exception e) {
            log.debug("랭킹 이름 해소 실패: puuid={}", puuid);
            return cached;
        }
    }

    // ──────────────────────────────────────────
    // 조회 전용 - DB에서 페이지 단위 + 페이지 puuid의 모스트 챔피언만 계산
    // ──────────────────────────────────────────
    @Transactional(readOnly = true)
    public Page<RankingRowDto> getRanking(QueueType queueType, Pageable pageable) {
        Page<LadderEntry> page = ladderEntryRepository
                .findByQueueTypeOrderByRankPositionAsc(queueType, pageable);

        List<String> pagePuuids = page.getContent().stream()
                .map(LadderEntry::getPuuid)
                .toList();
        Map<String, List<Integer>> mostChampionsByPuuid = topChampionsByPuuid(pagePuuids);

        return page.map(entry ->
                RankingRowDto.of(entry, mostChampionsByPuuid.getOrDefault(entry.getPuuid(), List.of())));
    }

    // 페이지에 보이는 puuid들에 대해서만 우리 DB 기준 상위 픽 championId 목록을 만든다.
    private Map<String, List<Integer>> topChampionsByPuuid(List<String> puuids) {
        if (puuids.isEmpty()) {
            return Map.of();
        }
        Map<String, List<ChampionPickCount>> byPuuid = participantRepository.findChampionPickCounts(puuids).stream()
                .collect(Collectors.groupingBy(ChampionPickCount::puuid));

        Map<String, List<Integer>> result = new HashMap<>();
        byPuuid.forEach((puuid, picks) -> {
            List<Integer> championIds = picks.stream()
                    .sorted(Comparator.comparingLong(ChampionPickCount::games).reversed())
                    .limit(mostChampionCount)
                    .map(ChampionPickCount::championId)
                    .toList();
            result.put(puuid, championIds);
        });
        return result;
    }

    // 정렬 전용 평탄화 행(티어 + LP + 전적).
    private record RankedRow(ApexTier tier, String puuid, int leaguePoints, int wins, int losses) {
    }
}
