package com.recordsite.backend.service;

import com.recordsite.backend.domain.ParticipantBuildOrder;
import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotParticipantResponse;
import com.recordsite.backend.entity.Match;
import com.recordsite.backend.entity.Participant;
import com.recordsite.backend.repository.MatchRepository;
import com.recordsite.backend.repository.ParticipantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class MatchWriter {

    private final MatchRepository matchRepository;
    private final ParticipantRepository participantRepository;
    private final ParticipantService participantService;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(String matchId, String puuid, RiotMatchResponse res,
                     Map<Integer, ParticipantBuildOrder> buildByParticipantId) {
        // 2. 참가자 목록 추출
        List<RiotParticipantResponse> participants = res.getInfo().getParticipants();

        // 3. 팀별 teamKills 계산 (100 = 블루, 200 = 레드)
        Map<Integer, Integer> teamKillsMap = participants.stream()
                .collect(Collectors.groupingBy(
                   RiotParticipantResponse::getTeamId,
                   Collectors.summingInt(RiotParticipantResponse::getKills)
                ));

        // 4. Match 저장
        Match match = matchRepository.save(Match.from(res));

        // 5. Participant 생성 시 teamKills + 빌드 순서 주입 후 saveAll
        List<Participant> participantEntities = participants.stream()
                .map(rp -> {
                    Participant p = Participant.from(rp, match);
                    p.setTeamKills(teamKillsMap.getOrDefault(rp.getTeamId(), 0));
                    ParticipantBuildOrder build = buildByParticipantId.get(rp.getParticipantId());
                    if (build != null) {
                        p.setSkillBuildOrder(build.skillBuildOrder());
                        p.setItemBuildOrder(build.itemBuildOrder());
                    }
                    return p;
                })
                .toList();
        participantRepository.saveAll(participantEntities);


        // 6. 내 Participant에 Summoner 연결
        Participant me = participantRepository.findByMatchIdAndPuuid(matchId, puuid);
        if (me != null) {
            participantService.linkSummonerToParticipant(me);
        }
    }

    @Transactional
    public void saveBuildOrders(String matchId, Map<Integer, ParticipantBuildOrder> buildByParticipantId) {
        Match match = matchRepository.findByMatchId(matchId);
        buildByParticipantId.forEach((participantId, build) -> participantRepository.updateBuildOrder(
                match, participantId, build.skillBuildOrder(), build.itemBuildOrder()));
    }

}
