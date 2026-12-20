package com.recordsite.backend.repository;

import com.recordsite.backend.entity.Match;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Set;

@Repository
public interface MatchRepository extends JpaRepository<Match, Long> {
    Match findByMatchId(String matchId);

    @Query("""
            SELECT m.matchId
            FROM Match m
            WHERE m.matchId IN :matchIds
            """)
    Set<String> findExistingMatchIds(@Param("matchIds") List<String> matchIds);

    // 참가자 전원의 빌드 순서가 빈 경기(타임라인 수집에 실패한 경기)만 고른다.
    @Query("""
            SELECT m.matchId
            FROM Match m
            WHERE m.matchId IN :matchIds
            AND NOT EXISTS (
                SELECT 1
                FROM Participant p
                WHERE p.match = m
                AND (p.skillBuildOrder IS NOT NULL OR p.itemBuildOrder IS NOT NULL)
            )
            """)
    List<String> findMatchIdsWithoutBuildOrder(@Param("matchIds") Set<String> matchIds);

}
