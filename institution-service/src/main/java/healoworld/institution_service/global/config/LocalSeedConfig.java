package healoworld.institution_service.global.config;

import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

// 로컬 개발용 시드(seed/local-seed.sql)를 local 프로필에서만 넣는다 (#300)
// 스키마는 Flyway가 관리하고, 시드는 Flyway 이력에 남기지 않는다
// → 시드를 넣은 DB도 프로필 없이 기동할 수 있고, 프로필을 빠뜨리면 시드만 안 들어간다
// ApplicationRunner는 컨텍스트 준비(Flyway 마이그레이션 포함)가 끝난 뒤 실행된다
// 파일이 없거나 SQL이 실패하면 예외가 그대로 올라가 기동이 실패한다 (조용히 넘어가지 않음)
@Slf4j
@Configuration
@Profile("local")
public class LocalSeedConfig {

    private static final String SEED_SCRIPT = "seed/local-seed.sql";

    @Bean
    public ApplicationRunner localSeedRunner(DataSource dataSource) {
        return args -> {
            ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new ClassPathResource(SEED_SCRIPT));
            populator.setSqlScriptEncoding("UTF-8");
            populator.setContinueOnError(false);   // 기본값이지만 의도를 드러내기 위해 명시
            populator.execute(dataSource);
            log.info("로컬 시드 실행 완료: {}", SEED_SCRIPT);
        };
    }
}
