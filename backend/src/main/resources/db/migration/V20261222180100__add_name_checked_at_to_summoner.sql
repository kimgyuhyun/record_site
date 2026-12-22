-- 저장된 이름의 주인이 바뀌었는지 Riot 에 마지막으로 확인한 시각.
-- NULL 은 확인한 적이 없다는 뜻이다. 이 컬럼을 모르는 이전 버전 애플리케이션이 넣은 행도 NULL 로 남아 다음 검색 때 확인된다.
ALTER TABLE summoner
    ADD COLUMN name_checked_at DATETIME(6) DEFAULT NULL;
