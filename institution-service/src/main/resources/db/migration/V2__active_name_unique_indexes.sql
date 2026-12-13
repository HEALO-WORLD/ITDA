-- 삭제되지 않은 행끼리 이름 중복을 막는 부분 unique 인덱스 2개 (db/manual에서 이관, 정의는 그대로)
-- 이름은 EquipmentService·ExamTypeService의 409 변환 기준이므로 바꾸지 않는다
-- 인덱스마다: 1) 중복 데이터가 있으면 실패 2) 같은 이름이 있으면 정의를 비교해 같으면 건너뛰고 다르면 실패 3) 없으면 생성
-- 기대 정의는 빈 PostgreSQL 18에 만든 인덱스의 pg_get_indexdef 결과 (스키마는 current_schema로 맞춤)
-- IF NOT EXISTS는 이름만 보므로 쓰지 않는다. INVALID 인덱스는 정의 문자열이 같아도 실패시킨다

DO $$
DECLARE
    v_name     constant text := 'uq_equipment_active_institution_name';
    v_expected constant text := format('CREATE UNIQUE INDEX %s ON %I.p_equipments USING btree (institution_id, name) WHERE (deleted_at IS NULL)', v_name, current_schema());
    v_oid      constant regclass := to_regclass(format('%I.%I', current_schema(), v_name));
    v_dup      bigint;
BEGIN
    SELECT count(*) INTO v_dup
    FROM (SELECT 1 FROM p_equipments WHERE deleted_at IS NULL GROUP BY institution_id, name HAVING count(*) > 1) d;
    IF v_dup > 0 THEN
        RAISE EXCEPTION '% 생성 불가: 삭제되지 않은 장비 중 (institution_id, name) 중복 %쌍. 중복을 정리한 뒤 다시 실행하세요', v_name, v_dup;
    END IF;

    IF v_oid IS NULL THEN
        CREATE UNIQUE INDEX uq_equipment_active_institution_name ON p_equipments (institution_id, name) WHERE deleted_at IS NULL;
        RAISE NOTICE '% 생성', v_name;
    ELSIF pg_get_indexdef(v_oid) IS DISTINCT FROM v_expected THEN
        RAISE EXCEPTION '% 검증 실패: 정의가 다름. 기대=[%] 실제=[%]', v_name, v_expected, coalesce(pg_get_indexdef(v_oid), '인덱스 아님');
    ELSIF NOT (SELECT indisvalid FROM pg_index WHERE indexrelid = v_oid) THEN
        RAISE EXCEPTION '% 검증 실패: INVALID 인덱스 (삭제 후 다시 실행하세요)', v_name;
    ELSE
        RAISE NOTICE '% 이미 있음, 정의 일치 → 건너뜀', v_name;
    END IF;
END
$$;

DO $$
DECLARE
    v_name     constant text := 'uq_exam_type_active_name_modality';
    v_expected constant text := format('CREATE UNIQUE INDEX %s ON %I.p_exam_types USING btree (name, modality) WHERE (deleted_at IS NULL)', v_name, current_schema());
    v_oid      constant regclass := to_regclass(format('%I.%I', current_schema(), v_name));
    v_dup      bigint;
BEGIN
    SELECT count(*) INTO v_dup
    FROM (SELECT 1 FROM p_exam_types WHERE deleted_at IS NULL GROUP BY name, modality HAVING count(*) > 1) d;
    IF v_dup > 0 THEN
        RAISE EXCEPTION '% 생성 불가: 삭제되지 않은 검사유형 중 (name, modality) 중복 %쌍. 중복을 정리한 뒤 다시 실행하세요', v_name, v_dup;
    END IF;

    IF v_oid IS NULL THEN
        CREATE UNIQUE INDEX uq_exam_type_active_name_modality ON p_exam_types (name, modality) WHERE deleted_at IS NULL;
        RAISE NOTICE '% 생성', v_name;
    ELSIF pg_get_indexdef(v_oid) IS DISTINCT FROM v_expected THEN
        RAISE EXCEPTION '% 검증 실패: 정의가 다름. 기대=[%] 실제=[%]', v_name, v_expected, coalesce(pg_get_indexdef(v_oid), '인덱스 아님');
    ELSIF NOT (SELECT indisvalid FROM pg_index WHERE indexrelid = v_oid) THEN
        RAISE EXCEPTION '% 검증 실패: INVALID 인덱스 (삭제 후 다시 실행하세요)', v_name;
    ELSE
        RAISE NOTICE '% 이미 있음, 정의 일치 → 건너뜀', v_name;
    END IF;
END
$$;
