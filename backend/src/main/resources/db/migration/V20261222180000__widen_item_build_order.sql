-- 구매가 많은 경기는 "아이템id:구매초" 목록이 1024자를 넘어 매치 전체 저장이 실패했다.
-- 길이만 늘리므로 기존 값은 그대로이고, 1024자로 매핑된 이전 버전 애플리케이션도 이 컬럼을 읽고 쓸 수 있다.
-- INPLACE 를 명시해 테이블을 복사해야 하는 상황이면 조용히 오래 잠그지 않고 실패하게 한다.
ALTER TABLE participant
    MODIFY COLUMN item_build_order VARCHAR(8192) DEFAULT NULL,
    ALGORITHM = INPLACE, LOCK = NONE;
