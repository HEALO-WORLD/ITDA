package healoworld.institution_service.global.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 로컬 시드 실행기는 local 프로필에서만 만들어져야 한다.
 * 다른 프로필(운영 default, test)에서 만들어지면 EC2·테스트 DB에 테스트 계정이 들어간다.
 * DB 없이 빈 생성 여부만 본다 (DataSource는 목, 시드 실행은 하지 않음)
 */
class LocalSeedConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(DataSource.class, () -> mock(DataSource.class))
            .withUserConfiguration(LocalSeedConfig.class);

    @Test
    @DisplayName("local 프로필이면 시드 실행기가 만들어진다.")
    void createdInLocalProfile() {
        runner.withPropertyValues("spring.profiles.active=local")
                .run(context -> assertThat(context).hasBean("localSeedRunner"));
    }

    @Test
    @DisplayName("프로필이 없거나(default) test 프로필이면 시드 실행기가 만들어지지 않는다.")
    void notCreatedOutsideLocalProfile() {
        runner.run(context -> assertThat(context).doesNotHaveBean(ApplicationRunner.class));
        runner.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(ApplicationRunner.class));
    }
}
