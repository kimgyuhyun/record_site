package com.recordsite.backend.service;

import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import com.recordsite.backend.dto.RiotAccountResponse;
import com.recordsite.backend.dto.RiotLeagueEntryResponse;
import com.recordsite.backend.dto.RiotSummonerResponse;
import com.recordsite.backend.dto.SummonerDto;
import com.recordsite.backend.entity.Summoner;
import com.recordsite.backend.repository.SummonerRepository;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 소환사 한 행을 검색·랭크 갱신·프로필 갱신·puuid 이관이 함께 쓴다. 실제 커밋과 유니크 제약으로 확인한다.
@SpringBootTest
class SummonerUpdateTest {

    private static final String TAG = "KR1";

    @Autowired SummonerService service;
    @Autowired LeagueService leagueService;
    @Autowired MatchService matchService;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource pool;
    @MockitoSpyBean SummonerRepository summoners;
    @MockitoBean RiotSummonerClient riotSummoner;
    @MockitoBean RiotLeagueClient riotLeague;
    @MockitoBean RiotMatchClient riotMatch;

    final String puuid = UUID.randomUUID().toString();
    final String oldName = "old-" + puuid;
    final String newName = "new-" + puuid;
    final String otherPuuid = "other-" + puuid;

    @BeforeEach
    void stubRiot() {
        when(riotSummoner.getSummonerByRiotId(newName, TAG)).thenAnswer(call -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            return riotProfile();
        });
    }

    @AfterEach
    void cleanup() {
        jdbc.update("delete from summoner where puuid in (?, ?, ?)", puuid, "moved-" + puuid, otherPuuid);
    }

    @Test
    @DisplayName("닉네임을 바꾼 소환사를 검색하면 기존 행의 프로필을 갱신하고 랭크는 유지한다")
    void renamedSummonerUpdatesExistingRow() {
        Long id = saveGoldSummoner().getId();

        SummonerDto found = service.findSummonerByRiotId(newName, TAG);

        assertThat(found.getName()).isEqualTo(newName);
        assertThat(found.getSoloTier()).isEqualTo("GOLD");
        Summoner stored = summoners.findBypuuid(puuid);
        assertThat(stored.getId()).isEqualTo(id);
        assertThat(stored.getName()).isEqualTo(newName);
        assertThat(stored.getProfileIconId()).isEqualTo(77);
        assertThat(stored.getLevel()).isEqualTo(500);
        assertThat(stored.getRevisionDate()).isEqualTo(1234L);
        assertThat(stored.getSoloTier()).isEqualTo("GOLD");
    }

    @Test
    @DisplayName("처음 검색되는 소환사를 동시에 조회해도 모두 성공하고 행은 하나만 생긴다")
    void concurrentFirstSearchesAllSucceed() throws Exception {
        int count = 8;
        CyclicBarrier barrier = new CyclicBarrier(count);
        when(riotSummoner.getSummonerByRiotId(newName, TAG)).thenAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return riotProfile();
        });

        int failures = 0;
        try (var executor = Executors.newFixedThreadPool(count)) {
            var calls = IntStream.range(0, count)
                    .mapToObj(i -> executor.submit(() -> service.findSummonerByRiotId(newName, TAG)))
                    .toList();
            for (var call : calls) {
                try {
                    assertThat(call.get(20, TimeUnit.SECONDS).getPuuid()).isEqualTo(puuid);
                } catch (ExecutionException e) {
                    failures++;
                }
            }
        }

        assertThat(failures).as("%d건 중 실패한 요청 수", count).isZero();
        assertThat(jdbc.queryForObject("select count(*) from summoner where puuid = ?", Integer.class, puuid)).isOne();
    }

    @Test
    @DisplayName("중복이 아닌 무결성 오류는 그대로 전파한다")
    void otherIntegrityErrorPropagates() {
        String tooLong = "x".repeat(256);
        when(riotSummoner.getSummonerByRiotId(tooLong, TAG)).thenReturn(riotProfile());

        assertThatThrownBy(() -> service.findSummonerByRiotId(tooLong, TAG))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(summoners.findBypuuid(puuid)).isNull();
    }

    @Test
    @DisplayName("저장된 소환사를 조회하는 사이 커밋된 랭크를 옛값으로 되돌리지 않는다")
    void lookupKeepsConcurrentRank() {
        saveGoldSummoner();
        List<Summoner> beforeCommit = summoners.findAllByNameAndTagLine(oldName, TAG);
        doAnswer(call -> {
            commitElsewhere("update summoner set solo_tier = 'PLATINUM' where puuid = ?", puuid);
            return beforeCommit;
        }).when(summoners).findAllByNameAndTagLine(oldName, TAG);

        service.findSummonerByRiotId(oldName, TAG);

        assertThat(column("solo_tier")).isEqualTo("PLATINUM");
    }

    @Test
    @DisplayName("프로필을 저장하는 사이 커밋된 랭크를 옛값으로 되돌리지 않는다")
    void profileUpdateKeepsConcurrentRank() {
        saveGoldSummoner();
        afterLoadingRow("update summoner set solo_tier = 'PLATINUM' where puuid = ?", puuid);

        service.findSummonerByRiotId(newName, TAG);

        assertThat(column("solo_tier")).isEqualTo("PLATINUM");
        assertThat(column("name")).isEqualTo(newName);
    }

    @Test
    @DisplayName("랭크를 저장하는 사이 커밋된 이름·아이콘을 옛값으로 되돌리지 않는다")
    void rankUpdateKeepsConcurrentProfile() {
        saveGoldSummoner();
        when(riotLeague.getLeagueEntriesByPuuid(puuid)).thenReturn(List.of(soloDiamond()));
        afterLoadingRow("update summoner set name = ?, profile_icon_id = 77 where puuid = ?", newName, puuid);

        leagueService.updateAndSaveLeague(puuid);

        assertThat(column("solo_tier")).isEqualTo("DIAMOND");
        assertThat(column("name")).isEqualTo(newName);
        assertThat(column("profile_icon_id")).isEqualTo("77");
    }

    @Test
    @DisplayName("랭크를 저장하는 사이 이관된 puuid를 옛값으로 되돌리지 않는다")
    void rankUpdateKeepsMigratedPuuid() {
        Long id = saveGoldSummoner().getId();
        when(riotLeague.getLeagueEntriesByPuuid(puuid)).thenReturn(List.of(soloDiamond()));
        afterLoadingRow("update summoner set puuid = ? where puuid = ?", "moved-" + puuid, puuid);

        leagueService.updateAndSaveLeague(puuid);

        assertThat(jdbc.queryForObject("select puuid from summoner where id = ?", String.class, id))
                .isEqualTo("moved-" + puuid);
    }

    @Test
    @DisplayName("전적 갱신은 이름을 두고 아이콘과 레벨을 갱신한다")
    void refreshUpdatesIconAndLevel() {
        saveGoldSummoner();
        when(riotMatch.getMatchIdsByPuuid(puuid, 0, 20)).thenReturn(List.of());
        when(riotSummoner.getSummonerByPuuid(puuid)).thenReturn(riotProfile());

        matchService.refreshMatchesByPuuid(puuid, RefreshProgress.NONE);

        assertThat(column("profile_icon_id")).isEqualTo("77");
        assertThat(column("level")).isEqualTo("500");
        assertThat(column("revision_date")).isEqualTo("1234");
        assertThat(column("name")).isEqualTo(oldName);
    }

    private Summoner saveGoldSummoner() {
        return summoners.save(Summoner.builder().puuid(puuid).name(oldName).tagLine(TAG)
                .profileIconId(1).level(30).soloTier("GOLD").soloRank("I").build());
    }

    // 행을 읽은 직후 다른 트랜잭션이 같은 행을 바꿔 커밋하는 순서를 고정한다.
    private void afterLoadingRow(String sql, Object... args) {
        // 스파이가 감싼 대상이 JPA 프록시라 callRealMethod 를 쓸 수 없어 같은 조회를 직접 한다.
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(call -> {
            Summoner loaded = em.createQuery("select s from Summoner s where s.puuid = :puuid", Summoner.class)
                    .setParameter("puuid", puuid).getSingleResult();
            if (first.getAndSet(false)) {
                commitElsewhere(sql, args);
            }
            return loaded;
        }).when(summoners).findBypuuid(puuid);
    }

    private void commitElsewhere(String sql, Object... args) {
        CompletableFuture.runAsync(() -> jdbc.update(sql, args)).orTimeout(10, TimeUnit.SECONDS).join();
    }

    private String column(String name) {
        return jdbc.queryForObject("select " + name + " from summoner where puuid = ?", String.class, puuid);
    }

    private RiotSummonerResponse riotProfile() {
        RiotSummonerResponse response = new RiotSummonerResponse();
        response.setPuuid(puuid);
        response.setProfileIconId(77);
        response.setSummonerLevel(500);
        response.setRevisionDate(1234L);
        return response;
    }

    private static RiotLeagueEntryResponse soloDiamond() {
        RiotLeagueEntryResponse entry = new RiotLeagueEntryResponse();
        entry.setQueueType("RANKED_SOLO_5x5");
        entry.setTier("DIAMOND");
        entry.setRank("IV");
        return entry;
    }

    @Test
    @DisplayName("옛 이름을 다른 사람이 가져갔으면 새 주인을 돌려주고 이전 주인의 이름을 고친다")
    void reassignedNameReturnsNewOwner() {
        saveGoldSummoner();
        stubNewOwnerOf(oldName);
        when(riotSummoner.getAccountByPuuid(puuid)).thenReturn(account(newName, TAG));

        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(otherPuuid);

        assertThat(column("name")).isEqualTo(newName);
        assertThat(column("solo_tier")).isEqualTo("GOLD");
        // 두 번째 검색은 저장된 새 주인으로 답한다
        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(otherPuuid);
        verify(riotSummoner, times(1)).getPuuidByRiotId(oldName, TAG);
    }

    @Test
    @DisplayName("이전 주인의 계정이 없어져 이름을 고칠 수 없어도 새 주인을 돌려준다")
    void reassignedNameWithDeletedPreviousOwner() {
        saveGoldSummoner();
        stubNewOwnerOf(oldName);
        when(riotSummoner.getAccountByPuuid(puuid)).thenThrow(riotError(HttpStatus.NOT_FOUND));

        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(otherPuuid);
        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(otherPuuid);
    }

    // 저장된 puuid 가 Riot 에서 무효가 된 경우다. 여기서 새 행을 만들면 전적 갱신 때의 puuid 이관이 막힌다.
    @Test
    @DisplayName("저장된 puuid를 Riot이 해석하지 못하면 주인이 바뀐 것으로 보지 않는다")
    void stalePuuidIsNotReassigned() {
        saveGoldSummoner();
        stubNewOwnerOf(oldName);
        when(riotSummoner.getAccountByPuuid(puuid)).thenThrow(riotError(HttpStatus.BAD_REQUEST));

        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(puuid);
        assertThat(summoners.findBypuuid(otherPuuid)).isNull();
    }

    @Test
    @DisplayName("이름 확인은 1시간에 한 번만 하고, 지나면 다시 한다")
    void nameCheckIsThrottled() {
        saveGoldSummoner();
        when(riotSummoner.getPuuidByRiotId(oldName, TAG)).thenReturn(puuid);

        service.findSummonerByRiotId(oldName, TAG);
        service.findSummonerByRiotId(oldName, TAG);
        verify(riotSummoner, times(1)).getPuuidByRiotId(oldName, TAG);

        jdbc.update("update summoner set name_checked_at = name_checked_at - interval 61 minute where puuid = ?", puuid);
        service.findSummonerByRiotId(oldName, TAG);
        verify(riotSummoner, times(2)).getPuuidByRiotId(oldName, TAG);
    }

    @Test
    @DisplayName("같은 이름을 동시에 검색해도 이름 확인은 한 번만 한다")
    void concurrentSearchesCheckNameOnce() throws Exception {
        int count = 8;
        Summoner stored = saveGoldSummoner();
        CyclicBarrier barrier = new CyclicBarrier(count);
        doAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return List.of(stored);
        }).when(summoners).findAllByNameAndTagLine(oldName, TAG);

        try (var executor = Executors.newFixedThreadPool(count)) {
            var calls = IntStream.range(0, count)
                    .mapToObj(i -> executor.submit(() -> service.findSummonerByRiotId(oldName, TAG)))
                    .toList();
            for (var call : calls) {
                assertThat(call.get(20, TimeUnit.SECONDS).getPuuid()).isEqualTo(puuid);
            }
        }

        verify(riotSummoner, times(1)).getPuuidByRiotId(oldName, TAG);
    }

    @Test
    @DisplayName("Riot이 실패하면 저장된 소환사로 응답하고 1시간 안에는 다시 부르지 않는다")
    void nameCheckFailureFallsBackToStored() {
        saveGoldSummoner();
        when(riotSummoner.getPuuidByRiotId(oldName, TAG)).thenAnswer(call -> {
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            throw new ResourceAccessException("timeout");
        });

        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(puuid);
        assertThat(service.findSummonerByRiotId(oldName, TAG).getPuuid()).isEqualTo(puuid);
        verify(riotSummoner, times(1)).getPuuidByRiotId(oldName, TAG);
    }

    private void stubNewOwnerOf(String name) {
        RiotSummonerResponse profile = riotProfile();
        profile.setPuuid(otherPuuid);
        when(riotSummoner.getPuuidByRiotId(name, TAG)).thenReturn(otherPuuid);
        when(riotSummoner.getSummonerByPuuid(otherPuuid)).thenReturn(profile);
    }

    private static RiotAccountResponse account(String gameName, String tagLine) {
        RiotAccountResponse account = new RiotAccountResponse();
        account.setGameName(gameName);
        account.setTagLine(tagLine);
        return account;
    }

    private static HttpClientErrorException riotError(HttpStatus status) {
        return HttpClientErrorException.create(status, "", HttpHeaders.EMPTY, new byte[0], null);
    }
}
