package com.recordsite.backend.service;

import com.recordsite.backend.entity.Participant;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.repository.ParticipantRepository;
import com.recordsite.backend.repository.SummonerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class PuuidMigration {
    private final SummonerRepository summoners;
    private final ParticipantRepository participants;

    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public String move(Summoner owner, Participant evidence, String candidate) {
        // Riot 응답을 기다리는 동안 다른 갱신이 이관하거나 근거를 변경했을 수 있다.
        String old = owner.getPuuid();
        Summoner current = summoners.lockForHealing(owner.getId());
        if (current == null || !old.equals(current.getPuuid())
                || !owner.getName().equals(current.getName()) || !owner.getTagLine().equals(current.getTagLine())) {
            return null;
        }
        Participant slot = participants.lockEvidence(evidence.getId());
        if (slot == null || !old.equals(slot.getPuuid())
                || !evidence.getParticipantId().equals(slot.getParticipantId())
                || !evidence.getMatch().getMatchId().equals(slot.getMatch().getMatchId())
                || summoners.findBypuuid(candidate) != null || participants.existsByPuuid(candidate)) {
            return null;
        }

        if (participants.repointPuuid(old, candidate) == 0 || summoners.repointPuuid(old, candidate) != 1) {
            throw new IllegalStateException("PUUID 이관 대상 불일치");
        }
        return candidate;
    }
}
