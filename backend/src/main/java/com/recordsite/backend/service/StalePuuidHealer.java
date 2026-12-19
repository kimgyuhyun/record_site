package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotMatchResponse;
import com.recordsite.backend.dto.RiotSummonerResponse;
import com.recordsite.backend.entity.Participant;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.repository.ParticipantRepository;
import com.recordsite.backend.repository.SummonerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class StalePuuidHealer {

    private final SummonerRepository summoners;
    private final ParticipantRepository participants;
    private final RiotSummonerClient accounts;
    private final RiotMatchClient matches;
    private final PuuidMigration migration;

    // 이름은 재사용될 수 있다. 저장된 경기의 같은 참가자 번호로 후보를 교차 검증한다.
    public String heal(String stalePuuid) {
        Summoner owner = summoners.findBypuuid(stalePuuid);
        if (owner == null || !stalePuuid.equals(owner.getPuuid())) {
            return null;
        }
        Participant evidence = participants.findFirstByPuuidOrderByMatch_GameCreationDescIdDesc(stalePuuid);
        if (evidence == null || evidence.getMatch() == null || !stalePuuid.equals(evidence.getPuuid())) {
            return null;
        }

        RiotSummonerResponse account = accounts.getSummonerByRiotId(owner.getName(), owner.getTagLine());
        String candidate = account == null ? null : account.getPuuid();
        if (candidate == null || candidate.isBlank() || candidate.equals(stalePuuid)) {
            return null;
        }

        String matchId = evidence.getMatch().getMatchId();
        RiotMatchResponse match = matches.getMatchById(matchId);
        if (match == null || match.getMetadata() == null || !matchId.equals(match.getMetadata().getMatchId())
                || match.getInfo() == null || match.getInfo().getParticipants() == null) {
            return null;
        }
        var slots = match.getInfo().getParticipants().stream()
                .filter(p -> p != null && evidence.getParticipantId().equals(p.getParticipantId()))
                .toList();
        if (slots.size() != 1 || !candidate.equals(slots.getFirst().getPuuid())) {
            return null;
        }
        return migration.move(owner, evidence, candidate);
    }
}
