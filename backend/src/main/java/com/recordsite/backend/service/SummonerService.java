package com.recordsite.backend.service;


import com.recordsite.backend.dto.RiotAccountResponse;
import com.recordsite.backend.dto.RiotSummonerResponse;
import com.recordsite.backend.dto.SummonerDto;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.exception.RiotApiBusyException;
import com.recordsite.backend.exception.SummonerNotFoundException;
import com.recordsite.backend.repository.SummonerRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class SummonerService {
    // 저장된 이름의 주인을 Riot 에 다시 확인하는 최소 간격. 이 시간 동안은 이름을 가져간 새 주인 대신 이전 주인이 조회될 수 있다.
    private static final Duration NAME_CHECK_INTERVAL = Duration.ofHours(1);

    private final SummonerRepository summonerRepository;
    private final RiotSummonerClient riotSummonerClient;
    private final SummonerWriter summonerWriter;

    // RiotId는 항상 gameName과 Tagline을 뜻한다.
    public SummonerDto findSummonerByRiotId(String gameName, String tagLine) {
        Summoner summoner = findStored(gameName, tagLine);
        if (summoner == null) {
            RiotSummonerResponse res = riotSummonerClient.getSummonerByRiotId(gameName, tagLine);
            if (res == null) {
                throw new SummonerNotFoundException(gameName);
            }
            summoner = saveSearched(res, gameName, tagLine);
        } else if (isNameCheckDue(summoner) && summonerWriter.claimNameCheck(summoner.getId(), NAME_CHECK_INTERVAL)) {
            summoner = recheckOwner(summoner, gameName, tagLine);
        }
        return SummonerDto.from(summoner);
    }

    // 같은 이름의 행이 여럿이면 입력과 같은 표기를 우선하고, 그다음은 가장 최근에 확인한 행을 쓴다.
    private Summoner findStored(String gameName, String tagLine) {
        return summonerRepository.findAllByNameAndTagLine(gameName, tagLine).stream()
                .max(Comparator.comparing((Summoner s) -> isSameRiotId(s.getName(), s.getTagLine(), gameName, tagLine))
                        .thenComparing(Summoner::getNameCheckedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .orElse(null);
    }

    private static boolean isNameCheckDue(Summoner summoner) {
        LocalDateTime checkedAt = summoner.getNameCheckedAt();
        return checkedAt == null || checkedAt.isBefore(LocalDateTime.now().minus(NAME_CHECK_INTERVAL));
    }

    // 이름의 주인이 그대로면 저장된 소환사를, 다른 사람이 가져갔으면 새 주인을 저장해 돌려준다.
    // 주인이 바뀌지 않으면 Riot 호출은 1회다. 지금 이 이름을 쓰는 계정이 없으면 저장된 소환사를 그대로 보여준다.
    private Summoner recheckOwner(Summoner stored, String gameName, String tagLine) {
        try {
            String ownerPuuid = riotSummonerClient.getPuuidByRiotId(gameName, tagLine);
            if (ownerPuuid == null || ownerPuuid.equals(stored.getPuuid())) {
                return stored;
            }
            // puuid 는 같은 사람이어도 바뀔 수 있다. 저장된 puuid 로 다른 이름이 조회될 때만 주인이 바뀐 것으로 본다.
            // puuid 가 낡았으면 400 이 와서 저장된 값으로 응답하고, 이관은 전적 갱신의 StalePuuidHealer 에 맡긴다.
            RiotAccountResponse previous = findAccount(stored.getPuuid());
            boolean renamed = previous != null && previous.getGameName() != null && previous.getTagLine() != null;
            if (renamed && isSameRiotId(previous.getGameName(), previous.getTagLine(), gameName, tagLine)) {
                return stored;
            }
            RiotSummonerResponse owner = riotSummonerClient.getSummonerByPuuid(ownerPuuid);
            if (owner == null) {
                return stored;
            }
            if (renamed) {
                summonerWriter.updateName(stored.getPuuid(), previous.getGameName(), previous.getTagLine());
            }
            return saveSearched(owner, gameName, tagLine);
        } catch (RestClientException | RiotApiBusyException e) {
            log.warn("소환사 이름 확인 실패, 저장된 값으로 응답: {}", e.getClass().getSimpleName());
            return stored;
        }
    }

    // 계정이 없어졌으면 null.
    private RiotAccountResponse findAccount(String puuid) {
        try {
            return riotSummonerClient.getAccountByPuuid(puuid);
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
    }

    private static boolean isSameRiotId(String name, String tagLine, String otherName, String otherTagLine) {
        return name.equalsIgnoreCase(otherName) && tagLine.equalsIgnoreCase(otherTagLine);
    }

    // v4 소환사 상세 정보에서는 게임이름과 태그를 안줘서 유저가 전달한 이름과 태그로 저장한다.
    private Summoner saveSearched(RiotSummonerResponse res, String gameName, String tagLine) {
        try {
            return summonerWriter.saveSearched(res, gameName, tagLine);
        } catch (DataIntegrityViolationException e) {
            // 동시에 들어온 다른 요청이 같은 puuid 를 먼저 넣었으면 롤백 뒤 새 트랜잭션에서 그 행을 찾아 갱신한다.
            // 중복이 아닌 무결성 오류는 두 번째 시도에서도 같은 예외가 나서 그대로 전파된다.
            return summonerWriter.saveSearched(res, gameName, tagLine);
        }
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
