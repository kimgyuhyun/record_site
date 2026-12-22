package com.recordsite.backend.entity;

import com.recordsite.backend.dto.RiotSummonerResponse;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.DynamicUpdate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@DynamicUpdate // 검색·프로필·랭크 갱신과 puuid 이관이 같은 행을 쓴다. 바꾸지 않은 컬럼은 덮어쓰지 않는다.
@Table(name = "summoner")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class Summoner {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "summoner_Id", nullable = true, unique = true)
    private String summonerId; // 랭크용 (deprecated 예정)

    @Column(nullable = false, unique = true)
    private String puuid;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private int profileIconId;

    @Column(nullable = false)
    private int level;

    @Column(nullable = false)
    private String tagLine;

    @Column(nullable = false)
    private long revisionDate;

    @OneToMany(mappedBy = "summoner", cascade = CascadeType.ALL)
    @Builder.Default
    private List<Participant> participantList = new ArrayList<>();

    // 솔로랭크
    @Column private String soloTier;
    @Column private String soloRank;
    @Column private Integer soloLp;
    @Column private Integer soloWins;
    @Column private Integer soloLosses;

    // 자유랭크
    @Column private String flexTier;
    @Column private String flexRank;
    @Column private Integer flexLp;
    @Column private Integer flexWins;
    @Column private Integer flexLosses;

    // 마지막 랭크 갱신 시각
    @Column private LocalDateTime rankUpdatedAt;

    // 이 이름의 주인이 바뀌었는지 Riot 에 마지막으로 확인한 시각. null 이면 확인한 적이 없다.
    @Column private LocalDateTime nameCheckedAt;

    public static Summoner from(RiotSummonerResponse res) {
        return Summoner.builder()
                .puuid(res.getPuuid())
                .profileIconId(res.getProfileIconId())
                .level(res.getSummonerLevel())
                .revisionDate(res.getRevisionDate())
                .build();
    }

    public void updateName(String name, String tagLine) {
        this.name = name;
        this.tagLine = tagLine;
        this.nameCheckedAt = LocalDateTime.now();
    }

    public void updateProfile(RiotSummonerResponse res) {
        this.profileIconId = res.getProfileIconId();
        this.level = res.getSummonerLevel();
        this.revisionDate = res.getRevisionDate();
    }

    public void updateSoloRank(String tier, String rank,
                               int lp, int wins, int losses) {
        this.soloTier = tier;
        this.soloRank = rank;
        this.soloLp = lp;
        this.soloWins = wins;
        this.soloLosses = losses;
    }

    public void updateFlexRank(String tier, String rank,
                               int lp, int wins, int losses) {
        this.flexTier = tier;
        this.flexRank = rank;
        this.flexLp = lp;
        this.flexWins = wins;
        this.flexLosses = losses;
    }

    public void clearRanks() {
        this.soloTier = null;
        this.soloRank = null;
        this.soloLp = null;
        this.soloWins = null;
        this.soloLosses = null;
        this.flexTier = null;
        this.flexRank = null;
        this.flexLp = null;
        this.flexWins = null;
        this.flexLosses = null;
    }

    public void stampRankUpdateAt() {
        this.rankUpdatedAt = LocalDateTime.now();
    }
}
