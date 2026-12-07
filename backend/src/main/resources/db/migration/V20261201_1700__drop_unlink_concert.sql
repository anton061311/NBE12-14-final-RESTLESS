-- 드롭과 공연의 연결을 없앤다 (#740). 일반 드롭은 공연과 연결하지 않는다 (티켓팅 주최자 정책 8-1절).
-- 앱은 이제 concert_id를 읽지도 쓰지도 않는다. 컬럼 삭제는 모든 앱 서버가 새 이미지로 바뀐 뒤 별도 마이그레이션으로 한다.
-- 같은 DB를 쓰는 이전 버전 앱이 아직 이 컬럼을 매핑하므로, 여기서 지우면 배포 중에 그 서버의 드롭 조회가 실패한다.
ALTER TABLE drops DROP FOREIGN KEY fk_drops_concert;
ALTER TABLE drops MODIFY COLUMN concert_id BIGINT NULL COMMENT '#740 이후 쓰지 않음. 후속 마이그레이션에서 삭제';
