package healoworld.institution_service.presentation.controller;

import healoworld.institution_service.domain.entity.Institution;
import healoworld.institution_service.domain.enums.InstitutionType;
import healoworld.institution_service.infrastructure.repository.EquipmentRepository;
import healoworld.institution_service.infrastructure.repository.ExamTypeRepository;
import healoworld.institution_service.infrastructure.repository.InstitutionRepository;
import healoworld.institution_service.support.PostgresContainerSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 같은 이름 등록 요청을 HTTP로 동시에 보내 응답 코드를 확인한다.
 * 서비스의 사전 중복 조회를 함께 통과한 요청은 부분 unique 인덱스(V2)에서 막히고, 서비스가 인덱스 이름으로 409로 바꿔야 한다.
 * 각 요청이 실제로 커밋해야 충돌이 나므로 테스트 트랜잭션을 쓰지 않고, 끝나면 직접 지운다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ActiveNameDuplicateConcurrencyIntegrationTest extends PostgresContainerSupport {

    private static final int REQUEST_COUNT = 10;
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([A-Z_]+)\"");

    @LocalServerPort
    int port;

    @Autowired
    InstitutionRepository institutionRepository;
    @Autowired
    EquipmentRepository equipmentRepository;
    @Autowired
    ExamTypeRepository examTypeRepository;

    private final HttpClient client = HttpClient.newHttpClient();

    @AfterEach
    void cleanUp() {
        equipmentRepository.deleteAllInBatch();
        examTypeRepository.deleteAllInBatch();
        institutionRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("같은 기관에 같은 이름의 장비 등록을 동시에 보내면 1건만 201이고 나머지는 409 DUPLICATE_EQUIPMENT_NAME이다.")
    void createEquipment_concurrent() throws Exception {
        Institution exam = institutionRepository.save(
                Institution.create("X영상센터", InstitutionType.EXAM, "서울시 서초구", "10000003"));

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/v1/institutions/" + exam.getId() + "/equipments"))
                .header("Content-Type", "application/json")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Institution-Id", exam.getId().toString())
                .header("X-Role", "EXAMINER")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"CT-1\",\"modality\":\"CT\"}"))
                .build();

        Map<String, Integer> results = sendConcurrently(request);

        assertThat(results).containsExactlyInAnyOrderEntriesOf(Map.of(
                "201", 1,
                "409 DUPLICATE_EQUIPMENT_NAME", REQUEST_COUNT - 1));
        assertThat(equipmentRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 이름·검사 방식의 검사유형 등록을 동시에 보내면 1건만 201이고 나머지는 409 DUPLICATE_EXAM_TYPE이다.")
    void createExamType_concurrent() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/v1/exam-types"))
                .header("Content-Type", "application/json")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Role", "ADMIN")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"뇌 MRI\",\"modality\":\"MRI\"}"))
                .build();

        Map<String, Integer> results = sendConcurrently(request);

        assertThat(results).containsExactlyInAnyOrderEntriesOf(Map.of(
                "201", 1,
                "409 DUPLICATE_EXAM_TYPE", REQUEST_COUNT - 1));
        assertThat(examTypeRepository.count()).isEqualTo(1);
    }

    // 모든 스레드가 준비되면 동시에 보내고, "상태코드 오류코드"별 건수를 돌려준다
    private Map<String, Integer> sendConcurrently(HttpRequest request) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(REQUEST_COUNT);
        CountDownLatch ready = new CountDownLatch(REQUEST_COUNT);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        for (int i = 0; i < REQUEST_COUNT; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                return client.send(request, HttpResponse.BodyHandlers.ofString());
            }));
        }
        ready.await();
        start.countDown();

        Map<String, Integer> results = new TreeMap<>();
        for (Future<HttpResponse<String>> future : futures) {
            HttpResponse<String> response = future.get();
            String key = String.valueOf(response.statusCode());
            if (response.statusCode() >= 400) {
                Matcher matcher = CODE.matcher(response.body());
                key += " " + (matcher.find() ? matcher.group(1) : "NO_CODE");
            }
            results.merge(key, 1, Integer::sum);
        }
        executor.shutdown();
        System.out.println("CONCURRENT_RESULT " + request.uri().getPath() + " " + results);
        return results;
    }
}
