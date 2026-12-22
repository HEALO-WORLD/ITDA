package healoworld.referral_service.global.tracing;

import healoworld.referral_service.global.config.QuerydslConfig;
import healoworld.referral_service.support.PostgresContainerSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 수동 SQL(db/manual/equipment_incident_trace_parent.sql)이 기존 데이터가 있는 이전 버전 테이블에 안전하게 적용되는지 확인한다 (테스트 전용 PostgreSQL)
 * <p>
 * - 이전 버전 테이블은 현재 엔티티 테이블을 복제(LIKE ... INCLUDING ALL)한 뒤 trace_parent만 지워 별도 스키마에 만든다
 * - 이전 버전 앱의 INSERT(trace_parent 없는 컬럼 목록)가 마이그레이션 뒤에도 성공하는지로 롤백 호환을 확인한다
 */
@DataJpaTest
@Import(QuerydslConfig.class)   // 같은 슬라이스에 뜨는 Querydsl 커스텀 리포지토리용
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EquipmentIncidentTraceParentSchemaTest extends PostgresContainerSupport {

    private static final String SCRIPT = "db/manual/equipment_incident_trace_parent.sql";
    private final String schema = "legacy_" + UUID.randomUUID().toString().replace("-", "");

    @Autowired private DataSource dataSource;

    @AfterEach
    void dropSchema() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    @DisplayName("엔티티 매핑(ddl-auto)이 만드는 컬럼과 수동 SQL이 만드는 컬럼이 같다: varchar(55), nullable, 기본값 없음")
    void entityMappingMatchesManualSql() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(column(connection, "public")).containsExactlyInAnyOrderEntriesOf(expectedColumn());
        }
    }

    @Test
    @DisplayName("기존 행이 있는 이전 버전 테이블에 두 번 적용해도 성공하고, 기존 행은 NULL, 인덱스는 늘지 않으며, 이전 버전 앱의 INSERT도 계속 성공한다")
    void appliesToLegacyTableWithRowsRepeatably() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            createLegacyTable(connection);
            insertAsLegacyApp(connection, 1L);
            int indexesBefore = indexCount(connection);

            applyScript(connection);
            applyScript(connection);

            assertThat(column(connection, schema)).containsExactlyInAnyOrderEntriesOf(expectedColumn());
            assertThat(indexCount(connection)).isEqualTo(indexesBefore);
            insertAsLegacyApp(connection, 2L);
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("select count(*), count(trace_parent) from " + schema + ".p_equipment_incidents")) {
                rs.next();
                assertThat(rs.getLong(1)).isEqualTo(2);
                assertThat(rs.getLong(2)).isZero();
            }
        }
    }

    @Test
    @DisplayName("다른 트랜잭션이 테이블을 잡고 있으면 lock_timeout(3s)으로 실패하고 아무것도 바꾸지 않는다. 락이 풀린 뒤 다시 적용하면 성공한다")
    void lockTimeoutLeavesTableUnchanged() throws SQLException {
        try (Connection holder = dataSource.getConnection(); Connection migrator = dataSource.getConnection()) {
            createLegacyTable(migrator);
            insertAsLegacyApp(migrator, 1L);

            // 진행 중인 긴 트랜잭션(예: 장애 조회 작업의 SELECT ... FOR UPDATE)을 흉내 낸다
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("select * from " + schema + ".p_equipment_incidents for update");
            }

            long started = System.nanoTime();
            assertThatThrownBy(() -> applyScript(migrator))
                    .rootCause()
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("55P03"));
            long waitedMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat(waitedMillis).isBetween(2_500L, 10_000L);

            // 스크립트의 BEGIN으로 연 트랜잭션이 실패 상태로 남아 있으므로 ROLLBACK 문으로 정리하고 컬럼이 추가되지 않았는지 본다
            try (Statement statement = migrator.createStatement()) {
                statement.execute("ROLLBACK");
            }
            resetSearchPath(migrator);
            assertThat(column(migrator, schema)).isEmpty();

            holder.rollback();
            applyScript(migrator);
            assertThat(column(migrator, schema)).containsExactlyInAnyOrderEntriesOf(expectedColumn());
        }
    }

    // ------------------------------------------------------------------

    private void createLegacyTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("CREATE TABLE " + schema + ".p_equipment_incidents (LIKE public.p_equipment_incidents INCLUDING ALL)");
            statement.execute("ALTER TABLE " + schema + ".p_equipment_incidents DROP COLUMN trace_parent");
        }
        assertThat(column(connection, schema)).isEmpty();
    }

    // 이전 버전 앱이 보내는 INSERT: trace_parent를 컬럼 목록에 넣지 않는다 (가상 데이터)
    private void insertAsLegacyApp(Connection connection, long seq) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    insert into %s.p_equipment_incidents
                      (id, source_event_id, equipment_id, institution_id, reason, status, occurred_at, start_at, end_at,
                       retry_count, created_at, updated_at)
                    values ('%s', '%s', '%s', '%s', '가상 장애 사유 %d', 'OCCURRED', now(), now(), now() + interval '1 hour',
                            0, now(), now())
                    """.formatted(schema, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), seq));
        }
    }

    private void applyScript(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
        }
        try {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(SCRIPT));
        } finally {
            resetSearchPath(connection);
        }
    }

    // 풀 커넥션을 돌려주기 전에 세션 search_path를 되돌린다. 실패한 트랜잭션 안이면 RESET이 거부되므로 ROLLBACK 뒤 다시 부른다
    private static void resetSearchPath(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            statement.execute("RESET search_path");
        } catch (SQLException ignored) {
            // 트랜잭션이 실패 상태: 호출한 쪽이 ROLLBACK 후 다시 정리한다
        }
    }

    private static Map<String, Object> expectedColumn() {
        Map<String, Object> expected = new HashMap<>();
        expected.put("data_type", "character varying");
        expected.put("character_maximum_length", 55);
        expected.put("is_nullable", "YES");
        expected.put("column_default", null);
        return expected;
    }

    private static Map<String, Object> column(Connection connection, String schema) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("""
                     select data_type, character_maximum_length, is_nullable, column_default
                     from information_schema.columns
                     where table_schema = '%s' and table_name = 'p_equipment_incidents' and column_name = 'trace_parent'
                     """.formatted(schema))) {
            Map<String, Object> found = new HashMap<>();
            if (rs.next()) {
                found.put("data_type", rs.getString(1));
                found.put("character_maximum_length", rs.getInt(2));
                found.put("is_nullable", rs.getString(3));
                found.put("column_default", rs.getString(4));
            }
            return found;
        }
    }

    private int indexCount(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "select count(*) from pg_indexes where schemaname = '" + schema + "' and tablename = 'p_equipment_incidents'")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
