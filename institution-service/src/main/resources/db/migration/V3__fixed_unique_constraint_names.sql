-- 자동 이름 unique 제약 2개에 고정 이름을 붙인다 (서비스가 제약 이름으로 409를 판정할 수 있게, #301)
--   p_users.login_id                     → uk_users_login_id
--   p_institutions.care_institution_code → uk_institutions_care_institution_code
-- DB마다 자동 이름이 다를 수 있으므로(빈 DB는 PostgreSQL 기본 이름, ddl-auto update DB는 Hibernate 이름일 수 있음)
-- 기존 이름을 적지 않고, 해당 컬럼 하나만으로 된 unique 제약을 카탈로그에서 찾아 이름을 바꾼다
-- 대상이 없거나 2개 이상이면 실패, 이미 새 이름이면 건너뛴다

DO $$
DECLARE
    v_table constant text := 'p_users';
    v_col   constant text := 'login_id';
    v_new   constant text := 'uk_users_login_id';
    v_names text[];
BEGIN
    SELECT array_agg(c.conname::text ORDER BY c.conname) INTO v_names
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attname = v_col
    WHERE c.conrelid = to_regclass(format('%I.%I', current_schema(), v_table))
      AND c.contype = 'u'
      AND c.conkey = ARRAY[a.attnum];

    IF coalesce(cardinality(v_names), 0) <> 1 THEN
        RAISE EXCEPTION '%.% 단일 컬럼 unique 제약이 1개가 아님 (찾은 제약: %)', v_table, v_col, coalesce(array_to_string(v_names, ', '), '없음');
    ELSIF v_names[1] = v_new THEN
        RAISE NOTICE '% 이미 있음 → 건너뜀', v_new;
    ELSE
        EXECUTE format('ALTER TABLE %I RENAME CONSTRAINT %I TO %I', v_table, v_names[1], v_new);
        RAISE NOTICE '% → % 이름 변경', v_names[1], v_new;
    END IF;
END
$$;

DO $$
DECLARE
    v_table constant text := 'p_institutions';
    v_col   constant text := 'care_institution_code';
    v_new   constant text := 'uk_institutions_care_institution_code';
    v_names text[];
BEGIN
    SELECT array_agg(c.conname::text ORDER BY c.conname) INTO v_names
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attname = v_col
    WHERE c.conrelid = to_regclass(format('%I.%I', current_schema(), v_table))
      AND c.contype = 'u'
      AND c.conkey = ARRAY[a.attnum];

    IF coalesce(cardinality(v_names), 0) <> 1 THEN
        RAISE EXCEPTION '%.% 단일 컬럼 unique 제약이 1개가 아님 (찾은 제약: %)', v_table, v_col, coalesce(array_to_string(v_names, ', '), '없음');
    ELSIF v_names[1] = v_new THEN
        RAISE NOTICE '% 이미 있음 → 건너뜀', v_new;
    ELSE
        EXECUTE format('ALTER TABLE %I RENAME CONSTRAINT %I TO %I', v_table, v_names[1], v_new);
        RAISE NOTICE '% → % 이름 변경', v_names[1], v_new;
    END IF;
END
$$;
