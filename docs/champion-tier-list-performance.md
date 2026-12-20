# 티어표 집계 성능 측정과 재검토 기준

## 질문

캐시(10분)가 만료되면 실행하는 티어표 전체 집계를 지금 바꿔야 하는가?

## 측정 조건

개발 PC의 일회용 MySQL 8.4.13 컨테이너(CPU 1개, 메모리 512MB, InnoDB 버퍼 풀 256MB)에서 V1 스키마에 생성 데이터를 누적했다. 각 경기에는 참가자 10명이 있으며, 랭크 큐(420/440)만 포지션과 밴 데이터를 갖는다. 각 쿼리의 첫 실행(first)과 이후 5회 실행의 중앙값(median)을 측정했다. 개발 PC에서 잰 시간은 운영 ARM 서버의 절대 응답 시간과 다를 수 있다.

참가자 집계의 조인, 포지션 조건, 큐 필터, 그룹과 승리 합계가 실제 리포지토리와 동일함을 확인했다. 밴 집계는 같은 필터를 적용하며, nullable 큐 조건을 전체·솔로 쿼리로 나눴다. 측정 프로시저는 반환된 집계의 행 수와 합계도 계산한다.

## 결과

단위는 ms. all은 전체 큐, solo는 큐 420이다.

| 경기 수 | 쿼리 | 전 first | 전 median | 후 first | 후 median | rows_out | games | wins |
|---:|---|---:|---:|---:|---:|---:|---:|---:|
| 500 | stats_all | 8.7 | 7.9 | 8.1 | 7.3 | 467 | 3,110 | 1,555 |
| 500 | stats_solo | 4.9 | 4.3 | 5.4 | 4.0 | 425 | 2,500 | 1,250 |
| 500 | ban_all | 1.3 | 0.9 | 0.9 | 0.9 | 170 | 3,110 | 0 |
| 500 | ban_solo | 1.0 | 0.9 | 1.0 | 0.9 | 170 | 2,500 | 0 |
| 10,000 | stats_all | 176.8 | 162.5 | 174.6 | 161.1 | 850 | 69,720 | 34,860 |
| 10,000 | stats_solo | 91.1 | 90.6 | 91.5 | 90.2 | 850 | 50,000 | 25,000 |
| 10,000 | ban_all | 19.8 | 20.2 | 22.3 | 19.4 | 170 | 69,720 | 0 |
| 10,000 | ban_solo | 19.6 | 18.7 | 19.7 | 20.7 | 170 | 50,000 | 0 |
| 50,000 | stats_all | 1,406.2 | 7,474.3 | 446.5 | 347.9 | 850 | 349,750 | 174,875 |
| 50,000 | stats_solo | 2,840.2 | 3,151.7 | 240.1 | 260.8 | 850 | 250,010 | 125,005 |
| 50,000 | ban_all | 169.6 | 142.3 | 122.4 | 100.4 | 170 | 349,750 | 0 |
| 50,000 | ban_solo | 155.6 | 145.9 | 106.6 | 98.4 | 170 | 250,010 | 0 |

모든 12개 전후 비교에서 rows_out, games, wins가 일치했고 rows_out은 최대 850이었다.

EXPLAIN의 선택 인덱스와 접근 방식은 다음과 같다. m은 matches, p는 participant이며 괄호 안은 type이다.

| 경기 수 | 쿼리 | 추가 전 | 추가 후 |
|---:|---|---|---|
| 500 | stats_all | m idx_matches_queue_id (index), p uk_participant_match_slot (ref) | 동일 |
| 500 | stats_solo | m idx_matches_queue_id (ref), p uk_participant_match_slot (ref) | 동일 |
| 10,000 | stats_all | m idx_matches_queue_id (index), p uk_participant_match_slot (ref) | 동일 |
| 10,000 | stats_solo | m idx_matches_queue_id (ref), p uk_participant_match_slot (ref) | 동일 |
| 50,000 | stats_all | p NULL (ALL), m PRIMARY (eq_ref) | p idx_perf_tier (index, Using index), m PRIMARY (eq_ref) |
| 50,000 | stats_solo | m idx_matches_queue_id (ref), p uk_participant_match_slot (ref) | m idx_matches_queue_id (ref), p idx_perf_tier (ref, Using index) |

밴 집계는 제공된 측정 SQL에서 EXPLAIN을 실행하지 않아 선택 인덱스는 미검증이다.

## 해석

500경기 및 1만 경기에서는 후보 인덱스가 선택되지 않는다. 5만 경기에서는 참가자 데이터 356MB와 기존 인덱스 124MB가 버퍼 풀 256MB를 초과했다. 전체 집계의 첫 실행과 중앙값은 1.4초와 7.5초로 편차가 크다. 이 구간에서 테이블 페이지를 메모리에 유지하기 어려워 디스크 읽기가 늘어나는 것으로 해석할 수 있다. 실제 물리 읽기 횟수는 미측정이다.

5만 경기에서 후보 인덱스는 커버링 인덱스로 선택되어 전체 집계 중앙값을 약 21.5배, 솔로 집계를 약 12.1배 개선했다.

## 결정

운영에서 포지션이 기록된 경기는 약 416건(2026-12-20 공개 티어표 API 기준으로 제공된 참고값)이다. 500경기에서 집계 중앙값이 10ms 미만이므로 지금 인덱스와 통계 테이블을 추가하지 않는다. 쓰이지 않는 인덱스는 저장 공간과 쓰기 비용을 늘린다.

## 재검토 기준

티어표 API의 games 합 ÷ 10이 20,000을 넘거나 캐시가 빈 상태의 응답이 1초를 넘으면 이 스크립트로 다시 측정한다. 첫 후보는 participant(match_id, team_position, champion_id, champion_name, win) 인덱스다. 그것으로 부족할 때만 주기적으로 전체를 다시 계산하는 통계 테이블을 검토한다.

## 한계

생성 데이터의 분포는 실제와 다르다. 동시 요청의 중복 집계는 다루지 않는다. 운영 DB의 집계 시간과 캐시 미스 API 전체 응답 시간은 미검증이다.

## 재현 방법

저장소 루트에서 다음 PowerShell 명령을 한 번에 실행한다. 측정용 컨테이너 이름은 전용이며 호스트 포트는 열지 않는다.

```powershell
cd "C:\match project\record_site"
docker run -d --rm --name codex-perf-mysql -m 512m --cpus 1 -e MYSQL_ROOT_PASSWORD=ci -e MYSQL_DATABASE=loldb mysql:8.4 --innodb-buffer-pool-size=256M --skip-log-bin
function Invoke-Perf($q){ docker exec codex-perf-mysql mysql --protocol=tcp -uroot -pci loldb -e $q 2>$null }
for($i=0;$i -lt 60;$i++){ Invoke-Perf "select 1" | Out-Null; if($LASTEXITCODE -eq 0){break}; Start-Sleep 1 }
docker cp "backend\src\main\resources\db\migration\V1__init_schema.sql" codex-perf-mysql:/tmp/schema.sql
docker cp "docs\perf\tier-list-seed.sql" codex-perf-mysql:/tmp/seed.sql
docker cp "docs\perf\tier-list-measure.sql" codex-perf-mysql:/tmp/measure.sql
Invoke-Perf "source /tmp/schema.sql"
Invoke-Perf "source /tmp/seed.sql"
$prev=0
foreach($n in 500,10000,50000){
  Invoke-Perf "CALL perf_seed($prev, $n); ANALYZE TABLE participant, matches, match_ban;" | Out-Null
  $prev=$n
  "== $n before"; Invoke-Perf "source /tmp/measure.sql"
  Invoke-Perf "CREATE INDEX idx_perf_tier ON participant (match_id, team_position, champion_id, champion_name, win); ANALYZE TABLE participant;" | Out-Null
  "== $n after"; Invoke-Perf "source /tmp/measure.sql"
  Invoke-Perf "DROP INDEX idx_perf_tier ON participant;"
}
Invoke-Perf "SELECT table_name, ROUND(data_length/1048576) data_mb, ROUND(index_length/1048576) index_mb FROM information_schema.tables WHERE table_schema='loldb' AND table_name='participant'"
docker stop codex-perf-mysql
```
