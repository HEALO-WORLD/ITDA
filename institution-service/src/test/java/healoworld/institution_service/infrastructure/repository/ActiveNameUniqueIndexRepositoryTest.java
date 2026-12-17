package healoworld.institution_service.infrastructure.repository;

import healoworld.institution_service.domain.entity.Equipment;
import healoworld.institution_service.domain.entity.ExamType;
import healoworld.institution_service.domain.enums.Modality;
import healoworld.institution_service.support.PostgresContainerSupport;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Flyway V2의 부분 unique 인덱스를 실제 DB 제약으로 확인한다.
 * Hibernate validate는 인덱스를 검사하지 않으므로, 위반을 직접 일으켜 인덱스 이름과 부분 조건을 확인한다.
 * 서비스의 409 변환은 이 인덱스 이름에 의존한다 (EquipmentService, ExamTypeService).
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class ActiveNameUniqueIndexRepositoryTest extends PostgresContainerSupport {

    private static final String EQUIPMENT_INDEX = "uq_equipment_active_institution_name";
    private static final String EXAM_TYPE_INDEX = "uq_exam_type_active_name_modality";

    @Autowired
    EquipmentRepository equipmentRepository;

    @Autowired
    ExamTypeRepository examTypeRepository;

    @Test
    @DisplayName("같은 기관에 삭제되지 않은 같은 이름의 장비를 두 번 저장하면 장비명 인덱스 위반이 난다.")
    void equipment_duplicateActiveName() {
        UUID institutionId = UUID.randomUUID();
        equipmentRepository.saveAndFlush(Equipment.create(institutionId, "CT-1", Modality.CT));

        assertThatThrownBy(() -> equipmentRepository.saveAndFlush(Equipment.create(institutionId, "CT-1", Modality.MRI)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(constraintName(e)).isEqualTo(EQUIPMENT_INDEX));
    }

    @Test
    @DisplayName("삭제된 장비와는 같은 이름으로 다시 저장할 수 있다 (WHERE deleted_at IS NULL).")
    void equipment_sameNameAsDeleted() {
        UUID institutionId = UUID.randomUUID();
        equipmentRepository.saveAndFlush(deleted(Equipment.create(institutionId, "CT-1", Modality.CT)));

        Equipment saved = equipmentRepository.saveAndFlush(Equipment.create(institutionId, "CT-1", Modality.CT));

        assertThat(saved.getId()).isNotNull();
    }

    @Test
    @DisplayName("삭제되지 않은 같은 이름·같은 검사 방식의 검사유형을 두 번 저장하면 검사유형 인덱스 위반이 난다.")
    void examType_duplicateActiveNameAndModality() {
        examTypeRepository.saveAndFlush(ExamType.create("뇌 MRI", Modality.MRI));

        assertThatThrownBy(() -> examTypeRepository.saveAndFlush(ExamType.create("뇌 MRI", Modality.MRI)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(constraintName(e)).isEqualTo(EXAM_TYPE_INDEX));
    }

    @Test
    @DisplayName("삭제된 검사유형과는 같은 이름·검사 방식으로 다시 저장할 수 있다 (WHERE deleted_at IS NULL).")
    void examType_sameNameAsDeleted() {
        examTypeRepository.saveAndFlush(deleted(ExamType.create("뇌 MRI", Modality.MRI)));

        ExamType saved = examTypeRepository.saveAndFlush(ExamType.create("뇌 MRI", Modality.MRI));

        assertThat(saved.getId()).isNotNull();
    }

    // 서비스의 translateConstraint와 같은 방식으로 원인 사슬에서 제약 이름을 꺼낸다
    private static String constraintName(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                return violation.getConstraintName();
            }
        }
        return null;
    }

    // 삭제 메서드를 거치지 않고 deletedAt에 직접 값을 넣는다 (인덱스 조건만 확인)
    private static <T> T deleted(T entity) {
        ReflectionTestUtils.setField(entity, "deletedAt", LocalDateTime.now());
        return entity;
    }
}
