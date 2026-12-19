package com.recordsite.backend.service;

import com.recordsite.backend.domain.ParticipantBuildOrder;
import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotMatchTimelineResponse;
import com.recordsite.backend.repository.MatchRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class MatchSaveHelper {

    private final MatchRepository matchRepository;
    private final RiotMatchClient riotMatchClient;
    private final MatchWriter writer;

    public boolean saveMatchWithParticipants(String matchId, String puuid) {
        if (matchRepository.findByMatchId(matchId) != null) {
            return false;
        }

        // 1. Riot API 호출
        RiotMatchResponse res = riotMatchClient.getMatchById(matchId);
        if (res == null || res.getInfo() == null) {
            throw new IllegalStateException("Riot API 응답이 null. matchId=" + matchId);
        }

        var builds = fetchBuildOrders(matchId);
        try {
            writer.save(matchId, puuid, res, builds);
            return true;
        } catch (DataIntegrityViolationException e) {
            // 독립 트랜잭션 롤백 후 다른 수집자가 커밋한 경기만 중복으로 처리한다.
            if (matchRepository.findByMatchId(matchId) != null) {
                return false;
            }
            throw e;
        }
    }

    // 타임라인 호출 + 파싱. 실패(404/429/타임아웃/파싱오류 등) 시 빈 맵을 돌려주어 매치 저장에 영향 주지 않는다.
    private Map<Integer, ParticipantBuildOrder> fetchBuildOrders(String matchId) {
        try {
            RiotMatchTimelineResponse timeline = riotMatchClient.getMatchTimelineById(matchId);
            return ParticipantBuildOrder.parseByParticipantId(timeline);
        } catch (Exception e) {
            log.warn("타임라인 조회/파싱 실패, 빌드순서 없이 저장: matchId={}, error={}", matchId, e.getMessage());
            return Map.of();
        }
    }
}
