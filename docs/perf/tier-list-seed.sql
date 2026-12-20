CREATE TABLE perf_slot (i INT PRIMARY KEY);
INSERT INTO perf_slot VALUES (1),(2),(3),(4),(5),(6),(7),(8),(9),(10);

DELIMITER //
CREATE PROCEDURE perf_seed(lo INT, hi INT)
BEGIN
  DECLARE a INT DEFAULT lo;
  DECLARE b INT;
  SET SESSION cte_max_recursion_depth = 100000;
  WHILE a < hi DO
    SET b = LEAST(a + 5000, hi);

    INSERT INTO matches (id, match_id, queue_id, map_id, game_creation, game_duration, game_mode, game_type,
        game_version, platform_id, blue_first_baron, blue_first_blood, blue_first_dragon, blue_first_inhibitor,
        blue_first_rift_herald, blue_first_tower, red_first_baron, red_first_blood, red_first_dragon,
        red_first_inhibitor, red_first_rift_herald, red_first_tower)
    WITH RECURSIVE s (n) AS (SELECT a + 1 UNION ALL SELECT n + 1 FROM s WHERE n < b)
    SELECT n, CONCAT('KR_', 7000000000 + n),
           ELT(1 + FLOOR(RAND(n) * 10), 420, 420, 420, 420, 420, 440, 440, 450, 450, 1700),
           11, 1760000000000 + n * 1000, 1800, 'CLASSIC', 'MATCHED_GAME', '15.24.123.4567', 'KR',
           0, 1, 0, 0, 1, 1, 1, 0, 1, 0, 0, 0
    FROM s;

    INSERT INTO match_ban (match_id, champion_id, pick_turn, team_id)
    SELECT m.id, 1 + FLOOR(POW(RAND(), 1.6) * 170), d.i, IF(d.i <= 5, 100, 200)
    FROM matches m JOIN perf_slot d
    WHERE m.id > a AND m.id <= b AND m.queue_id IN (420, 440);

    -- LIMIT 은 파생 테이블을 먼저 확정시켜 champion_id 와 champion_name 이 같은 난수를 쓰게 한다.
    INSERT INTO participant (match_id, participant_id, team_id, win, champion_id, champion_name, team_position,
        individual_position, puuid, game_name, tag_line, skill_build_order, item_build_order,
        assists, champion_level, deaths, detector_wards_placed, double_kills, first_blood_kill, first_tower_kill,
        gold_earned, gold_spent, item0, item1, item2, item3, item4, item5, item6, kills, largest_killing_spree,
        largest_multi_kill, longest_time_spent_living, neutral_minions_killed, penta_kills, quadra_kills,
        spell1, spell1_casts, spell2, spell2_casts, spell3_casts, spell4_casts, stat_perk_defense, stat_perk_flex,
        stat_perk_offense, team_kills, time_ccing_others, total_minions_killed, total_time_cc_dealt,
        total_time_spent_dead, triple_kills, vision_score, vision_wards_bought, wards_killed, wards_placed,
        total_damage_dealt, total_damage_dealt_to_champions, total_damage_shielded_on_teammates,
        total_damage_taken, total_heal, total_heals_on_teammates)
    SELECT x.id, x.i, IF(x.i <= 5, 100, 200), IF(x.i <= 5, x.id % 2, 1 - x.id % 2), x.c, CONCAT('Champion', x.c),
           IF(x.queue_id IN (420, 440),
              ELT(IF(RAND() < 0.85, 1 + x.c % 5, 1 + (x.i - 1) % 5), 'TOP', 'JUNGLE', 'MIDDLE', 'BOTTOM', 'UTILITY'), ''),
           'TOP', RPAD(SHA2(FLOOR(RAND() * 60000), 256), 78, 'x'), CONCAT('player', x.i), 'KR1',
           'QWEQQRQWQWRWWEEREE', REPEAT('1055@2,3006@410,', 18),
           5, 16, 5, 1, 0, 0, 0,
           11000, 10500, 1055, 3006, 3031, 6672, 3036, 3072, 3340, 6, 3,
           1, 600, 10, 0, 0,
           4, 100, 12, 60, 50, 10, 5001, 5008,
           5005, 30, 10, 180, 100,
           120, 0, 20, 2, 3, 10,
           150000, 20000, 0,
           25000, 5000, 0
    FROM (SELECT m.id, m.queue_id, d.i, 1 + FLOOR(POW(RAND(), 1.4) * 170) c
          FROM matches m JOIN perf_slot d
          WHERE m.id > a AND m.id <= b LIMIT 1000000) x;
    COMMIT;
    SET a = b;
  END WHILE;
END//

-- 1회 예열 뒤 5회 실행한 중앙값(ms). rows_out·games 로 전후 결과가 같은지 함께 본다.
CREATE PROCEDURE perf_measure(label VARCHAR(20), body TEXT)
BEGIN
  DECLARE n INT DEFAULT 0;
  DECLARE started DATETIME(6);
  DROP TEMPORARY TABLE IF EXISTS perf_run;
  CREATE TEMPORARY TABLE perf_run (run_no INT, ms DECIMAL(12, 1));
  SET @perf_sql = CONCAT('SELECT COUNT(*), SUM(games), SUM(wins) INTO @r, @g, @w FROM (', body, ') t');
  PREPARE stmt FROM @perf_sql;
  WHILE n < 6 DO
    SET started = SYSDATE(6);
    EXECUTE stmt;
    INSERT INTO perf_run VALUES (n, TIMESTAMPDIFF(MICROSECOND, started, SYSDATE(6)) / 1000);
    SET n = n + 1;
  END WHILE;
  DEALLOCATE PREPARE stmt;
  SELECT label, MAX(IF(run_no = 0, ms, NULL)) first_ms,
         CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(GROUP_CONCAT(IF(run_no > 0, ms, NULL) ORDER BY ms), ',', 3), ',', -1) AS DECIMAL(12, 1)) median_ms,
         @r rows_out, @g games, @w wins
  FROM perf_run;
END//
DELIMITER ;
