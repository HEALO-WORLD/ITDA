package healoworld.institution_service.infrastructure.repository;

import healoworld.institution_service.domain.entity.Institution;
import healoworld.institution_service.domain.entity.User;
import healoworld.institution_service.domain.enums.InstitutionType;
import healoworld.institution_service.support.PostgresContainerSupport;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Flyway V3가 붙인 고정 제약 이름을 실제 DB 위반으로 확인한다.
 * Hibernate validate는 제약 이름을 검사하지 않으므로, 이름이 바뀌면 이 테스트가 잡는다.
 * 회원가입·기관 등록의 409 판정을 제약 이름 기반으로 바꾸는 작업(#301)이 이 이름에 의존한다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class UniqueConstraintNameRepositoryTest extends PostgresContainerSupport {

    @Autowired
    UserRepository userRepository;

    @Autowired
    InstitutionRepository institutionRepository;

    @Test
    @DisplayName("같은 login_id로 두 번 저장하면 uk_users_login_id 위반이 난다.")
    void user_duplicateLoginId() {
        Institution institution = institutionRepository.saveAndFlush(
                Institution.create("A의원", InstitutionType.REQUESTER, "서울시 강남구", "10000001"));
        userRepository.saveAndFlush(User.signup("user01", "encoded-password", institution));

        assertThatThrownBy(() -> userRepository.saveAndFlush(User.signup("user01", "encoded-password", institution)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(constraintName(e)).isEqualTo("uk_users_login_id"));
    }

    @Test
    @DisplayName("같은 care_institution_code로 두 번 저장하면 uk_institutions_care_institution_code 위반이 난다.")
    void institution_duplicateCareInstitutionCode() {
        institutionRepository.saveAndFlush(
                Institution.create("A의원", InstitutionType.REQUESTER, "서울시 강남구", "10000001"));

        assertThatThrownBy(() -> institutionRepository.saveAndFlush(
                Institution.create("B의원", InstitutionType.REQUESTER, "서울시 마포구", "10000001")))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(constraintName(e)).isEqualTo("uk_institutions_care_institution_code"));
    }

    // 원인 사슬에서 Hibernate가 추출한 제약 이름을 꺼낸다
    private static String constraintName(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                return violation.getConstraintName();
            }
        }
        return null;
    }
}
