package com.recordsite.backend.repository;

import com.recordsite.backend.entity.Summoner;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface SummonerRepository extends JpaRepository<Summoner, Long> {
    Summoner findBypuuid(String puuid);
    // 이름은 유니크하지 않다. 계정이 없어진 이전 주인의 행이 같은 이름으로 남을 수 있고,
    // 정렬 규칙이 악센트를 구분하지 않아 다른 이름이 함께 조회되기도 한다.
    List<Summoner> findAllByNameAndTagLine(String name, String tagLine);
    List<Summoner> findAllByName(String name);
    List<Summoner> findByNameContainingIgnoreCase(String name);

    @Modifying
    @Query("""
            update Summoner s set s.nameCheckedAt = :now
            where s.id = :id and (s.nameCheckedAt is null or s.nameCheckedAt < :before)
            """)
    int claimNameCheck(@Param("id") Long id, @Param("now") LocalDateTime now, @Param("before") LocalDateTime before);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Summoner s where s.id = :id")
    Summoner lockForHealing(@Param("id") Long id);

    // 계정의 puuid 가 Riot 쪽에서 바뀐 경우, 저장된 소환사 행을 새 puuid 로 이관한다(자가치유).
    @Modifying(clearAutomatically = true)
    @Query("update Summoner s set s.puuid = :newPuuid where s.puuid = :oldPuuid")
    int repointPuuid(@Param("oldPuuid") String oldPuuid, @Param("newPuuid") String newPuuid);
}
