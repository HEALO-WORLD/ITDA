-- institution_db 기준 스키마 (V1)
-- 만든 방법: 빈 PostgreSQL 18에 Hibernate ddl-auto=create로 생성 → pg_dump --schema-only --no-owner --no-privileges
-- 정리: psql 전용 명령(\restrict), 세션 SET, pg_dump 주석, 스키마 접두어(public.)를 뺐다
-- 스키마만 둔다 (INSERT 없음). db/manual의 부분 unique 인덱스 2개는 별도 마이그레이션으로 둔다

CREATE TABLE p_equipment_exam_types (
    duration_minutes integer NOT NULL,
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    equipment_id uuid NOT NULL,
    exam_type_id uuid NOT NULL,
    id uuid NOT NULL,
    updated_by uuid
);

CREATE TABLE p_equipment_operating_hours (
    end_time time(0) without time zone NOT NULL,
    start_time time(0) without time zone NOT NULL,
    week integer NOT NULL,
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    equipment_id uuid NOT NULL,
    id uuid NOT NULL,
    updated_by uuid
);

CREATE TABLE p_equipment_status_histories (
    changed_at timestamp(6) without time zone NOT NULL,
    changed_by uuid NOT NULL,
    equipment_id uuid NOT NULL,
    id uuid NOT NULL,
    from_status character varying(20) NOT NULL,
    to_status character varying(20) NOT NULL,
    reason character varying(500) NOT NULL,
    CONSTRAINT p_equipment_status_histories_from_status_check CHECK (((from_status)::text = ANY ((ARRAY['OPERATIONAL'::character varying, 'MAINTENANCE'::character varying, 'FAILED'::character varying])::text[]))),
    CONSTRAINT p_equipment_status_histories_to_status_check CHECK (((to_status)::text = ANY ((ARRAY['OPERATIONAL'::character varying, 'MAINTENANCE'::character varying, 'FAILED'::character varying])::text[])))
);

CREATE TABLE p_equipments (
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    downtime_revision bigint NOT NULL,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    id uuid NOT NULL,
    institution_id uuid NOT NULL,
    updated_by uuid,
    downtime_status character varying(20),
    manual_status character varying(20),
    modality character varying(20) NOT NULL,
    status character varying(20) NOT NULL,
    name character varying(50) NOT NULL,
    CONSTRAINT p_equipments_downtime_status_check CHECK (((downtime_status)::text = ANY ((ARRAY['OPERATIONAL'::character varying, 'MAINTENANCE'::character varying, 'FAILED'::character varying])::text[]))),
    CONSTRAINT p_equipments_manual_status_check CHECK (((manual_status)::text = ANY ((ARRAY['OPERATIONAL'::character varying, 'MAINTENANCE'::character varying, 'FAILED'::character varying])::text[]))),
    CONSTRAINT p_equipments_modality_check CHECK (((modality)::text = ANY ((ARRAY['CT'::character varying, 'MRI'::character varying])::text[]))),
    CONSTRAINT p_equipments_status_check CHECK (((status)::text = ANY ((ARRAY['OPERATIONAL'::character varying, 'MAINTENANCE'::character varying, 'FAILED'::character varying])::text[])))
);

CREATE TABLE p_exam_types (
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    id uuid NOT NULL,
    updated_by uuid,
    modality character varying(20) NOT NULL,
    name character varying(50) NOT NULL,
    CONSTRAINT p_exam_types_modality_check CHECK (((modality)::text = ANY ((ARRAY['CT'::character varying, 'MRI'::character varying])::text[])))
);

CREATE TABLE p_institutions (
    active boolean NOT NULL,
    care_institution_code character varying(8),
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    id uuid NOT NULL,
    updated_by uuid,
    name character varying(100) NOT NULL,
    address character varying(255),
    type character varying(255) NOT NULL,
    CONSTRAINT p_institutions_type_check CHECK (((type)::text = ANY ((ARRAY['REQUESTER'::character varying, 'EXAM'::character varying, 'PLATFORM'::character varying])::text[])))
);

CREATE TABLE p_partnership_histories (
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    id uuid NOT NULL,
    partnership_id uuid NOT NULL,
    updated_by uuid,
    from_status character varying(20),
    to_status character varying(20) NOT NULL,
    CONSTRAINT p_partnership_histories_from_status_check CHECK (((from_status)::text = ANY ((ARRAY['PENDING'::character varying, 'ACTIVE'::character varying, 'REJECTED'::character varying, 'TERMINATED'::character varying])::text[]))),
    CONSTRAINT p_partnership_histories_to_status_check CHECK (((to_status)::text = ANY ((ARRAY['PENDING'::character varying, 'ACTIVE'::character varying, 'REJECTED'::character varying, 'TERMINATED'::character varying])::text[])))
);

CREATE TABLE p_partnerships (
    approved_at timestamp(6) without time zone,
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    requested_at timestamp(6) without time zone NOT NULL,
    terminated_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    exam_institution_id uuid NOT NULL,
    id uuid NOT NULL,
    requester_institution_id uuid NOT NULL,
    updated_by uuid,
    status character varying(255) NOT NULL,
    CONSTRAINT p_partnerships_status_check CHECK (((status)::text = ANY ((ARRAY['PENDING'::character varying, 'ACTIVE'::character varying, 'REJECTED'::character varying, 'TERMINATED'::character varying])::text[])))
);

CREATE TABLE p_users (
    active boolean NOT NULL,
    created_at timestamp(6) without time zone,
    deleted_at timestamp(6) without time zone,
    updated_at timestamp(6) without time zone,
    created_by uuid,
    deleted_by uuid,
    id uuid NOT NULL,
    institution_id uuid NOT NULL,
    updated_by uuid,
    password character varying(100) NOT NULL,
    login_id character varying(255) NOT NULL,
    role character varying(255) NOT NULL,
    CONSTRAINT p_users_role_check CHECK (((role)::text = ANY ((ARRAY['REQUESTER'::character varying, 'EXAMINER'::character varying, 'ADMIN'::character varying])::text[])))
);

ALTER TABLE ONLY p_equipment_exam_types
    ADD CONSTRAINT p_equipment_exam_types_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_equipment_operating_hours
    ADD CONSTRAINT p_equipment_operating_hours_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_equipment_status_histories
    ADD CONSTRAINT p_equipment_status_histories_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_equipments
    ADD CONSTRAINT p_equipments_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_exam_types
    ADD CONSTRAINT p_exam_types_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_institutions
    ADD CONSTRAINT p_institutions_care_institution_code_key UNIQUE (care_institution_code);

ALTER TABLE ONLY p_institutions
    ADD CONSTRAINT p_institutions_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_partnership_histories
    ADD CONSTRAINT p_partnership_histories_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_partnerships
    ADD CONSTRAINT p_partnerships_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_users
    ADD CONSTRAINT p_users_login_id_key UNIQUE (login_id);

ALTER TABLE ONLY p_users
    ADD CONSTRAINT p_users_pkey PRIMARY KEY (id);

ALTER TABLE ONLY p_equipment_exam_types
    ADD CONSTRAINT uk_equipment_exam_type UNIQUE (equipment_id, exam_type_id);

ALTER TABLE ONLY p_equipment_operating_hours
    ADD CONSTRAINT uk_equipment_week UNIQUE (equipment_id, week);

ALTER TABLE ONLY p_partnerships
    ADD CONSTRAINT uk_partnership_pair UNIQUE (requester_institution_id, exam_institution_id);

CREATE INDEX ix_equipment_status_history_equipment_changed ON p_equipment_status_histories USING btree (equipment_id, changed_at, id);

ALTER TABLE ONLY p_partnerships
    ADD CONSTRAINT fk1ac4m79dfo503mb7wbekrvccl FOREIGN KEY (exam_institution_id) REFERENCES p_institutions(id);

ALTER TABLE ONLY p_partnership_histories
    ADD CONSTRAINT fk4tmt28w3g4navqk537msvd607 FOREIGN KEY (partnership_id) REFERENCES p_partnerships(id);

ALTER TABLE ONLY p_users
    ADD CONSTRAINT fk645qndsp54s22fw92s95xu94a FOREIGN KEY (institution_id) REFERENCES p_institutions(id);

ALTER TABLE ONLY p_partnerships
    ADD CONSTRAINT fksbixnr1u7txddjek56i4kd66y FOREIGN KEY (requester_institution_id) REFERENCES p_institutions(id);
