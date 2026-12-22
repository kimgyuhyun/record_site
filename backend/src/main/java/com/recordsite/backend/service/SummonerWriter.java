package com.recordsite.backend.service;

import com.recordsite.backend.dto.RiotLeagueEntryResponse;
import com.recordsite.backend.dto.RiotSummonerResponse;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.repository.SummonerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

// 소환사 행의 쓰기 전담. Riot 응답을 받은 뒤에 호출해 트랜잭션을 짧게 유지한다.
// 검색·프로필 갱신·랭크 갱신이 같은 행을 쓰므로, 트랜잭션 안에서 새로 읽은 엔티티의 바뀐 컬럼만 저장한다
// (Summoner 의 @DynamicUpdate). 트랜잭션 밖에서 읽은 엔티티를 save() 하면 그 사이 커밋된 값을 되돌린다.
@Service
@RequiredArgsConstructor
class SummonerWriter {

    private final SummonerRepository summonerRepository;

    // 이름이 바뀐 소환사는 puuid 로 기존 행을 찾아 갱신한다.
    @Transactional
    public Summoner saveSearched(RiotSummonerResponse res, String name, String tagLine) {
        Summoner summoner = summonerRepository.findBypuuid(res.getPuuid());
        if (summoner != null) {
            summoner.updateName(name, tagLine);
            summoner.updateProfile(res);
            return summoner;
        }
        summoner = Summoner.from(res);
        summoner.updateName(name, tagLine);
        return summonerRepository.save(summoner);
    }

    // 이름을 확인할 차례를 가져온다. Riot 을 부르기 전에 시각을 먼저 남기므로 동시에 검색해도 한 요청만 확인하고,
    // Riot 이 실패해도 다음 주기까지 다시 부르지 않는다.
    @Transactional
    public boolean claimNameCheck(Long id, Duration interval) {
        LocalDateTime now = LocalDateTime.now();
        return summonerRepository.claimNameCheck(id, now, now.minus(interval)) == 1;
    }

    @Transactional
    public void updateName(String puuid, String name, String tagLine) {
        Summoner summoner = summonerRepository.findBypuuid(puuid);
        if (summoner != null) {
            summoner.updateName(name, tagLine);
        }
    }

    @Transactional
    public void updateProfile(String puuid, RiotSummonerResponse res) {
        Summoner summoner = summonerRepository.findBypuuid(puuid);
        if (summoner != null) {
            summoner.updateProfile(res);
        }
    }

    // leagueEntries 는 정상 응답이어야 한다. 목록에 없는 큐는 언랭이므로 옛 랭크를 비운다.
    @Transactional
    public void updateRank(String puuid, List<RiotLeagueEntryResponse> leagueEntries) {
        Summoner summoner = summonerRepository.findBypuuid(puuid);
        summoner.clearRanks();

        for (RiotLeagueEntryResponse entry : leagueEntries) {
            if (entry.getQueueType().equals("RANKED_SOLO_5x5")) {
                summoner.updateSoloRank(
                        entry.getTier(), entry.getRank(),
                        entry.getLeaguePoints(), entry.getWins(), entry.getLosses()
                );
            }

            if (entry.getQueueType().equals("RANKED_FLEX_SR")) {
                summoner.updateFlexRank(
                        entry.getTier(), entry.getRank(),
                        entry.getLeaguePoints(), entry.getWins(), entry.getLosses()
                );
            }
        }
        summoner.stampRankUpdateAt();
    }
}
