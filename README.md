# NGINX

직접 만든 리버스 프록시를 스프링 주문 서비스 앞에 두고, 동시성·중복 요청·장애 문제를 재현하고 고친 기록을 남기는 프로젝트.

nginx 전체를 복제하는 게 목표가 아니다. 이벤트 루프와 리버스 프록시라는 핵심을 직접 만들고, 그 위에서 서비스가 어떻게 무너지는지 수치로 확인한다.

## 구조

```
클라이언트 → proxy (:8080) → order-service ×2 (:8081, :8082) → MySQL (:3306)
                                       └→ fake-payment (:9090)
```

| 모듈 | 내용 | 규칙 |
|---|---|---|
| `proxy/` | 정적 파일 서버 → HTTP 파서 → 이벤트 루프 → 리버스 프록시 | 순수 JDK. 런타임 의존성 금지 (테스트용 JUnit만) |
| `order-service/` | 상품 조회, 주문 생성, 주문 목록, 주문 취소 | Spring Boot + MySQL. 동시성 테스트는 Testcontainers MySQL로 |
| `fake-payment/` | 일부러 느리고, 실패하고, 늦게 응답하는 가짜 결제 서버 | 실험용 도구 |
| `load-test/` | 부하 스크립트와 측정 결과 | |
| `docs/experiments/` | 문제 하나당 문서 하나: 증상 → 원인 → 조치 → 수치 | [TEMPLATE.md](docs/experiments/TEMPLATE.md) |

## 실행

필요한 것: JDK 21, Docker

```bash
docker compose up -d
```

```bash
./gradlew :order-service:bootRun
```

```bash
./gradlew :order-service:bootRun --args='--server.port=8082'
```

```bash
./gradlew :fake-payment:bootRun
```

```bash
./gradlew :proxy:run
```

```bash
./gradlew test
```

`order-service` 테스트는 Testcontainers로 MySQL을 띄우므로 Docker가 켜져 있어야 한다.

### fake-payment 동작 바꾸기

| 값 | 기본 | 의미 |
|---|---|---|
| `payment.min-delay-ms` / `max-delay-ms` | 100 / 500 | 응답 지연 범위 |
| `payment.failure-rate` | 0.1 | 결제하지 않고 503을 돌려줄 확률 |
| `payment.hang-rate` | 0.0 | 결제는 승인하고 응답만 `hang-ms` 만큼 늦게 줄 확률 |
| `payment.hang-ms` | 10000 | 위 경우의 지연 |

```bash
./gradlew :fake-payment:bootRun --args='--payment.hang-rate=0.3'
```

`GET /payments/{orderId}` 로 그 주문에 실제로 결제된 건을 볼 수 있다. 2건 이상이면 중복 결제다.

## 로드맵

서비스를 먼저 한다. 채용에서 더 자주 묻는 쪽이고, 중간에 멈춰도 쓸 수 있는 결과가 남는다.

### 1부: 주문 서비스

- [ ] API 4개: 상품 조회, 주문 생성, 주문 목록, 주문 취소
- [ ] 재고 100개에 동시 주문 200건 테스트. 락 없이 실패하는 결과를 먼저 커밋
- [ ] 비관적 락(`@Lock(PESSIMISTIC_WRITE)`)과 낙관적 락(`@Version`)을 각각 적용해 정확히 100건만 성공시키고 비교
- [ ] 주문 100만 건 적재 후 목록 조회를 `EXPLAIN`으로 보며 인덱스 개선, 전후 측정
- [ ] 멱등키 컬럼 + 유니크 제약으로 중복 주문 방지

### 2부: 프록시

| 단계 | 만들 것 | 통과 기준 |
|---|---|---|
| 1 | `ServerSocket` 정적 파일 서버 (연결당 스레드 1개) | 브라우저에서 `proxy/www/`의 HTML과 이미지가 뜬다 |
| 2 | HTTP/1.1 파서: 헤더, Content-Length, keep-alive | 요청을 1바이트씩 쪼개 보내도 파싱된다 |
| 3 | `Selector` 기반 논블로킹 이벤트 루프 | 유휴 연결 수천 개를 붙여도 응답한다 |
| 4 | 리버스 프록시: 업스트림으로 전달하고 응답 중계 | order-service 앞에 두고 정상 동작한다 |
| 5 | 로드밸런싱, 타임아웃, 장애 서버 제외 | 부하 중 서버 하나를 죽여도 서비스가 유지된다 |
| 6 | 설정 파일, 무중단 리로드 | 리로드 중 끊기는 요청이 0건이다 |

- 3단계로 넘어가기 전에 1단계 서버가 동시 연결 몇 개에서 무너지는지 먼저 측정한다.
- TLS, HTTP/2, gzip, 모듈 시스템은 범위 밖이다.
- 직접 막아야 하는 것: `../` 경로 탈출, 헤더를 천천히 보내 연결을 붙잡는 공격(Slowloris).

### 3부: 프록시로 서비스 흔들기

| 프록시에서 할 일 | 서비스에서 터지는 문제 | 확인할 것 |
|---|---|---|
| 서버 2대로 분산 | `synchronized` 재고 차감이 뚫린다 | 트랜잭션, DB 락 |
| 타임아웃된 POST 재시도 | 주문이 두 번 들어간다 | 멱등성 (프록시는 POST 재시도 금지, 서버는 멱등키) |
| 동시 요청을 크게 늘림 | 느린 쿼리가 커넥션 풀을 점유해 전체가 504 | 커넥션 풀, 쿼리 |
| 부하 중 서버 하나 종료 | 처리 중이던 주문이 애매한 상태로 남는다 | 복구 |
| 요청 ID 헤더 전달 | 실패한 요청을 추적할 수 없다 | MDC 로그 |

재고 동시성과 중복 주문 두 개만 끝까지 해도 충분하다.

## 측정

같은 조건에서 플랫폼 스레드, 가상 스레드, 이벤트 루프, 실제 nginx를 wrk로 비교해 처리량, p99 지연, 메모리를 기록한다. 자세한 규칙은 [load-test/](load-test/README.md).

## 원칙

- 파서, 이벤트 루프, 프록시 중계는 직접 짠다. 설명할 수 없는 코드는 넣지 않는다.
- 고치기 전에 실패하는 테스트나 측정으로 먼저 재현하고, 재현 커밋과 수정 커밋을 나눈다.
- 결과는 [docs/experiments/](docs/experiments/)에 수치로 남긴다.
