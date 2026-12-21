package com.recordsite.backend.service;


import com.recordsite.backend.dto.RiotSummonerResponse;
import com.recordsite.backend.dto.SummonerDto;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.exception.SummonerNotFoundException;
import com.recordsite.backend.repository.SummonerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SummonerService {
    private final SummonerRepository summonerRepository;
    private final RiotSummonerClient riotSummonerClient;
    private final SummonerWriter summonerWriter;

    // RiotId는 항상 gameName과 Tagline을 뜻한다.
    public SummonerDto findSummonerByRiotId(String gameName, String tagLine) {
        Summoner summoner = summonerRepository.findByNameAndTagLine(gameName, tagLine);
        if (summoner == null) {
            RiotSummonerResponse res = riotSummonerClient.getSummonerByRiotId(gameName, tagLine);
            if (res == null) {
                throw new SummonerNotFoundException(gameName);
            }
            // v4 소환사 상세 정보에서는 게임이름과 태그를 안줘서 유저가 전달한 이름과 태그로 저장한다.
            try {
                summoner = summonerWriter.saveSearched(res, gameName, tagLine);
            } catch (DataIntegrityViolationException e) {
                // 동시에 들어온 다른 요청이 같은 puuid 를 먼저 넣었으면 롤백 뒤 새 트랜잭션에서 그 행을 찾아 갱신한다.
                // 중복이 아닌 무결성 오류는 두 번째 시도에서도 같은 예외가 나서 그대로 전파된다.
                summoner = summonerWriter.saveSearched(res, gameName, tagLine);
            }
        }
        return SummonerDto.from(summoner);
    }

    // 전적 갱신 때 아이콘과 레벨을 최신으로 맞춘다. summoner-v4 는 이름을 주지 않아 이름은 바꾸지 않는다.
    public void refreshProfile(String puuid) {
        RiotSummonerResponse res = riotSummonerClient.getSummonerByPuuid(puuid);
        if (res != null) {
            summonerWriter.updateProfile(puuid, res);
        }
    }

    public List<SummonerDto> searchByName(String name) {
        return summonerRepository
                .findByNameContainingIgnoreCase(name)
                .stream()
                .map(SummonerDto :: from)
                .toList();
    }

    public SummonerDto findByPuuid(String puuid) {
        return SummonerDto.from(summonerRepository.findBypuuid(puuid));
    }
}
