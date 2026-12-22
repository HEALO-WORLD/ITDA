-- referral_db. 장애 후속 처리 Trace 연결(Span Link)용 컬럼 추가. 애플리케이션이 자동 실행하지 않는다
--
-- - 장애를 처음 저장한 span의 W3C traceparent를 남긴다. 후속 처리 작업 span("incident task process")이 이 값을 Link로 가리킨다
-- - ddl-auto: update 환경에서는 새 버전 앱이 기동할 때 같은 컬럼을 추가한다. 이 파일은 배포 전에 운영자가 먼저 적용하는 용도다
--   (앱 기동 중 ALTER가 락을 기다리며 기동이 늦어지거나, 기다리는 동안 다른 쿼리가 막히는 상황을 피한다)
-- - 기본값 없는 nullable 컬럼 추가라 테이블을 다시 쓰지 않는다(메타데이터만 변경). 다만 ACCESS EXCLUSIVE 락이 잠깐 필요하므로
--   lock_timeout으로 대기를 제한한다. 시간 초과로 실패하면 아무것도 바뀌지 않으니, 긴 트랜잭션이 끝난 뒤 다시 실행한다
-- - 반복 실행해도 안전하다 (IF NOT EXISTS). 기본값·인덱스를 만들지 않는다
-- - 기존 행은 NULL로 남는다. backfill하지 않는다 (NULL이면 Span Link 없이 기존과 같이 처리된다)
-- - 롤백: 이전 버전 앱은 이 컬럼을 쓰지 않고 INSERT에서도 빼므로 컬럼을 그대로 둔 채 앱만 되돌린다. 컬럼을 지우지 않는다
BEGIN;
SET LOCAL lock_timeout = '3s';
ALTER TABLE p_equipment_incidents ADD COLUMN IF NOT EXISTS trace_parent varchar(55);
COMMIT;

-- 확인: data_type = character varying, character_maximum_length = 55, is_nullable = YES, column_default = NULL
SELECT column_name, data_type, character_maximum_length, is_nullable, column_default
FROM information_schema.columns
WHERE table_name = 'p_equipment_incidents' AND column_name = 'trace_parent';
