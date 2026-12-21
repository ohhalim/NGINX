# 직접 만드는 nginx: 백엔드 개발자를 위한 네트워크 I/O와 리버스 프록시

작성일: 2026-12-21

## 머리말

이 책의 목표는 하나다. 내 서비스 앞에서 돌고 있는 nginx 설정의 모든 줄을 내부 동작으로 설명하고, 그 동작을 순수 자바로 직접 만들어 수치로 확인하는 것이다.

스프링으로 일할 때는 내장 톰캣이 소켓, HTTP 파싱, 스레드 관리를 대신한다. 그 아래를 한 번 직접 짜 보면 "왜 앞에 nginx를 두는가", "동시 접속이 늘면 어디서 막히는가", “504는 누가 왜 보내는가”를 남의 말이 아니라 내 코드로 설명할 수 있다.

### 출발점: 운영 설정에서 나온 질문 5개

MembershipFlow의 `nginx/nginx.conf`를 nginx 공식 문서의 기본값과 함께 읽으면 아래 질문이 나온다. 이 책은 이 다섯 질문에 답하기 위해 쓰였다.

| 설정 | 질문 | 답이 있는 장 |
| --- | --- | --- |
| `worker_connections 1024`, `worker_processes` 미지정(기본 1개) | 스레드 하나가 연결 1024개를 어떻게 처리하나? 프록시 요청 하나가 연결 2개를 쓰면 동시에 몇 명까지 받나? | 3장, 5장 |
| `/api/`에 `proxy_http_version` 없음, 이미지 태그는 nginx:alpine(버전 고정 안 함) | nginx 1.29.7부터 기본값이 HTTP/1.1과 연결 재사용으로 바뀌었다. 운영 nginx는 백엔드 연결을 매번 새로 여는가, 재사용하는가? 그 차이는 얼마인가? | 1장, 6장 |
| `proxy_read_timeout` 기본 60초 | 백엔드가 61초 걸리면 클라이언트는 무엇을 받고, 스프링의 작업은 어떻게 되나? | 6장, 7장 |
| `proxy_buffering` 기본 on | 클라이언트가 느릴 때 톰캣 스레드는 언제 풀려나나? | 6장 |
| `/ws`의 `Upgrade`, `Connection` | 왜 이 두 헤더는 저절로 전달되지 않나? | 2장, 6장 |

### 완료 기준

1. 운영 `nginx.conf`의 각 줄에 대해 "내 구현에서는 이 코드가 그 역할"이라고 가리킬 수 있다.
2. 기본값 하나 이상이 미치는 영향을 같은 조건의 전후 수치로 보여 줄 수 있다.

### 다루지 않는 것

TLS, HTTP/2, gzip, 설정 파일 문법, 모듈 시스템은 뺀다. 작업량은 크지만 "적은 스레드로 많은 연결을 다루는 법"이라는 핵심과는 거리가 멀다. 로드밸런싱은 운영 설정에 백엔드가 1대뿐이라 선택 과제로 둔다.

### 읽는 법

- 1\~4장: 원리. TCP, HTTP, I/O 모델, 그리고 그것을 자바로 옮기는 법
- 5\~6장: nginx 구조와 리버스 프록시
- 7\~8장: 장애, 보안, 측정
- 9장: 실제 작업 순서. 단계마다 관련 장을 먼저 읽고 9장의 통과 기준으로 확인한다
- 10장: 내 운영 설정 줄별 해설
- 11장: 면접에서 받을 질문과 답의 뼈대

프록시 뒤에 둘 백엔드는 스프링 앱 하나면 충분하다. 저장소에 있는 `fake-payment`처럼 지연과 실패를 설정으로 조절할 수 있는 서버가 실험에 가장 잘 맞는다.

## 1장 TCP와 소켓

TCP는 메시지가 아니라 바이트 스트림이다. `read()` 한 번에 요청 하나가 온다는 보장이 없고, 이 사실 하나가 서버 코드의 구조를 정한다.

### 연결은 커널이 만들고, 앱은 꺼내 갈 뿐이다

클라이언트가 SYN을 보내고, 서버 커널이 SYN-ACK로 답하고, 클라이언트가 ACK를 보내면 연결이 완성된다. 이 3-way handshake는 커널이 처리한다. 앱의 `accept()`는 완성된 연결을 큐에서 하나 꺼내는 일이다.

커널은 큐를 두 개 둔다.

| 큐 | 들어 있는 것 | 크기를 정하는 값 |
| --- | --- | --- |
| 미완성 연결 큐 | SYN만 받은 연결 | 리눅스 `tcp_max_syn_backlog` |
| 완성 연결 큐 | handshake가 끝나 `accept()`를 기다리는 연결 | `listen(fd, backlog)`의 backlog, 상한은 `somaxconn` |

리눅스의 `somaxconn` 기본값은 커널 5.4부터 4096, 그 전에는 128이다. 앱이 `accept()`를 늦게 하면 완성 연결 큐가 차고, 새 연결은 지연되거나 실패한다. 이 맥의 `kern.ipc.somaxconn`은 128이다. 맥에서 부하 테스트를 하면 이 값에 먼저 걸릴 수 있다.

### 소켓은 파일 디스크립터다

커널 안의 연결 하나는 상태, 송신 버퍼, 수신 버퍼를 가진다. 앱은 이것을 정수 하나, 파일 디스크립터(fd)로 다룬다. 연결 하나가 fd 하나다.

프로세스가 열 수 있는 fd 수에는 한도(`ulimit -n`)가 있다. nginx 문서도 `worker_connections`가 이 한도를 넘을 수 없다고 적는다. 유휴 연결 수천 개를 붙이는 실험 전에 한도부터 확인한다. 이 맥의 셸에서는 `ulimit -n`이 1048576, `kern.maxfilesperproc`가 122880이다.

### 읽기와 쓰기는 커널 버퍼와의 복사다

- `read()`는 커널 수신 버퍼에 지금 있는 만큼만 가져온다. 1바이트일 수도 있고, 요청 세 개 반일 수도 있다.
- `write()`는 커널 송신 버퍼에 들어간 만큼만 성공한다. 블로킹 모드면 다 들어갈 때까지 기다리고, 논블로킹 모드면 일부만 쓰고 돌아온다.
- 상대가 읽지 않으면 상대 수신 버퍼가 차고, 이어서 내 송신 버퍼가 찬다. 그러면 `write()`가 더 이상 진행되지 않는다. 이것이 TCP 흐름 제어이고, 6장 백프레셔의 바닥이다.
- `read()`가 -1을 돌려주면 상대가 FIN을 보냈다는 뜻이다(EOF). 더 올 데이터가 없다.

그래서 서버는 연결마다 "지금까지 받은 바이트"와 "아직 못 보낸 바이트"를 들고 있어야 한다. 2장의 파서와 4장의 연결 상태 객체가 이 요구에서 나온다.

### 연결을 닫을 때 생기는 일

- 먼저 닫는 쪽이 FIN을 보낸다. `shutdownOutput()`으로 보내기만 닫고 읽기는 계속할 수도 있다(half-close).
- 읽지 않은 데이터가 남은 채 닫으면 RST가 나갈 수 있다. 그러면 상대가 아직 읽지 못한 응답까지 사라질 수 있다. RFC 9112 9.6절이 이 문제를 다룬다.
- 먼저 닫은 쪽의 연결은 TIME\_WAIT 상태로 한동안 남는다. 프록시가 백엔드 연결을 요청마다 열고 닫으면 TIME\_WAIT가 쌓이고, 매번 handshake 1왕복이 더 든다. 6장의 업스트림 연결 재사용은 이 비용을 없애려고 있다.

### 직접 확인하기

- `nc localhost 8080`으로 붙어 요청을 손으로 두 번에 나눠 보낸다. 서버가 첫 조각만 보고 응답하면 파서가 틀린 것이다.
- 맥은 `netstat -an | grep 8080`, 리눅스는 `ss -tan`으로 ESTABLISHED와 TIME\_WAIT 연결 수를 센다.
- 실험 전후로 `ulimit -n`을 기록한다.

## 2장 HTTP/1.1 메시지와 파싱

HTTP/1.1 파서가 하는 일은 바이트 스트림에서 요청 하나가 어디서 끝나는지 찾는 것이다. 끝을 잘못 찾으면 서버에서는 다음 요청이 깨지고, 프록시에서는 보안 사고(요청 스머글링)가 된다.

### 메시지 구조

RFC 9112 2.1절의 구조는 시작줄, 헤더 줄들, 빈 줄, 본문(없을 수도 있음) 순서다. 모든 줄은 CRLF(`\r\n`)로 끝난다.

```
GET /index.html HTTP/1.1\r\n
Host: localhost:8080\r\n
Connection: keep-alive\r\n
\r\n
```

- 요청줄은 `메서드 SP 대상 SP 버전`이다. RFC는 요청줄을 최소 8000바이트까지 받을 것을 권장하고, 대상이 너무 길면 414로 답한다.
- 받는 쪽은 CR 없이 LF만 와도 줄 끝으로 인정해도 된다(MAY). LF 없는 맨 CR은 거부하거나 공백으로 바꿔야 한다(MUST).
- 헤더 이름은 대소문자를 가리지 않는다. `content-length`와 `Content-Length`는 같은 헤더다.
- 헤더 크기에는 상한을 둔다. nginx 기본값은 `client_header_buffer_size 1k`, 이를 넘으면 `large_client_header_buffers 4 8k`를 쓴다. 상한이 없으면 헤더만으로 메모리를 채우는 공격이 가능하다.

### 본문 길이를 정하는 규칙

RFC 9112 6.3절은 순서가 있는 규칙이다. 요청을 받는 서버 기준으로 정리하면 이렇다.

1. `Transfer-Encoding: chunked`가 있으면 chunk 단위로 읽는다. `Content-Length`가 같이 오면 `Transfer-Encoding`이 이긴다. 다만 RFC는 이 조합을 요청 스머글링 시도일 수 있으니 오류로 다루라고 하고, 서버는 응답 후 반드시 연결을 닫아야 한다.
2. `Content-Length`만 있으면 그 바이트 수만큼 읽는다. 값이 잘못됐으면 400으로 답하고 연결을 닫아야 한다.
3. 둘 다 없는 요청은 본문 길이가 0이다.

응답은 규칙이 하나 더 있다. 길이 정보가 없는 응답은 연결이 닫힐 때까지가 본문이다. 프록시가 백엔드 응답을 읽을 때 이 경우를 처리해야 한다.

chunked 본문은 16진수 길이, CRLF, 데이터, CRLF가 반복되고 길이 0인 chunk로 끝난다.

```
5\r\n
hello\r\n
0\r\n
\r\n
```

### keep-alive와 파이프라이닝

HTTP/1.1은 기본이 지속 연결이다. `Connection: close`가 있으면 그 응답 뒤에 닫고, HTTP/1.0은 `keep-alive`가 있어야만 연결을 유지한다.

한 연결에 요청이 이어서 들어오므로, 파서는 요청 하나를 끝낸 뒤 남은 바이트를 다음 요청의 시작으로 넘겨야 한다. 클라이언트는 응답을 기다리지 않고 요청을 연달아 보낼 수도 있다(파이프라이닝). 이때 서버는 받은 순서대로 응답해야 한다.

nginx 기본값은 유휴 연결 유지 시간 `keepalive_timeout 75s`, 연결 하나당 최대 요청 수 `keepalive_requests 1000`이다.

### 상태 머신 파서

파서는 연결마다 "지금 어디까지 읽었나"라는 상태를 들고 있다. 버퍼에 바이트가 들어올 때마다 현재 상태에서 이어서 읽고, 모자라면 "더 필요함"을 돌려주고 멈춘다.

1. 요청줄: CRLF가 나올 때까지 모은다. 상한을 넘으면 414
2. 헤더: 빈 줄이 나올 때까지 한 줄씩 읽는다. 상한을 넘으면 431 또는 400
3. 본문 길이 결정: 위 규칙대로 고정 길이, chunked, 본문 없음 중 하나를 고른다
4. 본문: 남은 바이트 수를 세거나, chunk 크기와 데이터와 CRLF를 반복해 읽는다
5. 완료: 요청 하나를 넘기고, 남은 바이트를 들고 1로 돌아간다

파서 테스트는 두 가지면 된다.

- 정상 요청을 모든 위치에서 둘로 쪼개 보내도 같은 결과가 나온다. 1바이트씩 보내는 경우도 포함한다.
- 요청 두 개를 한 번에 붙여 보내면 두 개로 파싱된다.

### 요청 스머글링

프록시와 백엔드가 요청의 끝을 다르게 판단하면, 공격자는 프록시를 통과한 요청 하나 안에 두 번째 요청을 숨길 수 있다. 대표적인 경우가 `Content-Length`와 `Transfer-Encoding`이 함께 오는 요청이다. 내 프록시의 규칙은 단순하게 정한다. 둘이 함께 오거나 `Content-Length`가 여러 값이면 400으로 답하고 연결을 닫는다.

### hop-by-hop 헤더

어떤 헤더는 한 구간(hop)에서만 의미가 있다. RFC 9110 7.6.1절에 따르면 중개자는 전달 전에 `Connection` 헤더를 해석해 거기 나열된 필드를 지워야 하고, `Keep-Alive`, `TE`, `Transfer-Encoding`, `Upgrade`, `Proxy-Connection`도 지우는 것이 좋다(SHOULD).

그래서 nginx는 클라이언트의 `Upgrade` 헤더를 백엔드로 넘기지 않는다. WebSocket을 프록시하려면 `proxy_set_header Upgrade $http_upgrade;`와 `proxy_set_header Connection "upgrade";`로 다시 써 줘야 한다. 머리말의 다섯 번째 질문에 대한 답이 이것이다.

## 3장 I/O 모델

nginx의 핵심은 연결 수와 스레드 수를 떼어 놓은 것이다. 연결당 스레드 방식은 기다리는 연결마다 스레드를 하나씩 세워 두고, 이벤트 루프 방식은 스레드 하나가 "지금 처리할 수 있는 연결"만 골라 처리한다.

### 네 가지 방식

[C10K 문서](http://www.kegel.com/c10k.html)는 동시 연결 1만 개를 처리하는 전략을 이렇게 나눈다. 이 책에서 직접 만드는 것은 앞의 세 가지다.

| 방식 | 스레드 하나가 맡는 연결 | 기다리는 방법 | 이 책에서 |
| --- | --- | --- | --- |
| 블로킹 + 연결당 플랫폼 스레드 | 1개 | `read()`에서 스레드가 멈춘다 | 9장 1단계 |
| 블로킹 + 연결당 가상 스레드 | 1개(가상) | 가상 스레드만 멈추고, 실제 OS 스레드는 다른 일을 한다 | 9장 1단계 비교군 |
| 논블로킹 + 준비 알림(멀티플렉싱) | 여러 개 | epoll이나 kqueue가 준비된 연결 목록을 준다 | 9장 3단계, nginx |
| 비동기 I/O + 완료 알림 | 여러 개 | 커널이 작업을 끝내고 알려 준다 | 다루지 않음 |

### 연결당 스레드가 무너지는 지점

코드는 가장 단순하다. 연결 하나를 맡은 스레드가 읽고, 처리하고, 쓰고, 다시 읽는 과정을 위에서 아래로 실행한다.

문제는 기다리는 동안에도 스레드를 잡고 있다는 것이다. keep-alive 연결 1만 개가 아무 요청도 보내지 않으면 스레드 1만 개가 놀면서 메모리를 차지한다. 스레드가 많아지면 OS가 스레드를 바꾸는 컨텍스트 스위치 비용도 커진다.

[AOSA의 nginx 장](https://aosabook.org/en/v2/nginx.html)은 nginx가 유휴 keep-alive 연결 하나에 550바이트를 쓰고, 연결마다 프로세스나 스레드를 두는 서버는 흔히 연결당 1MB 이상을 쓴다고 적는다. 2012년 무렵의 수치이니 비교의 방향만 참고하고, 실제 차이는 9장 1단계에서 직접 잰다.

### 멀티플렉싱: select에서 epoll까지

- **select, poll**: 호출할 때마다 감시할 fd 목록 전체를 커널에 넘기고, 커널은 그 목록을 전부 훑는다. 감시하는 연결 수에 비례해 느려진다.
- **epoll(리눅스)**: 감시할 fd를 관심 목록(interest list)에 한 번만 등록한다(`epoll_ctl`). `epoll_wait`는 준비된 fd만 모아 둔 준비 목록(ready list)을 돌려준다. [epoll(7)](https://man7.org/linux/man-pages/man7/epoll.7.html)은 감시 fd가 많아도 잘 확장된다고 적는다.
- **kqueue(BSD, macOS)**: epoll과 같은 역할이다. nginx는 플랫폼에서 쓸 수 있는 방식 중 가장 효율적인 것을 [자동으로 고른다](https://nginx.org/en/docs/events.html).

준비 알림에는 두 가지 방식이 있다.

- **레벨 트리거(기본)**: 읽을 데이터가 남아 있는 한 매번 알려 준다.
- **엣지 트리거(`EPOLLET`)**: 상태가 바뀔 때만 알려 준다. man 페이지의 예에서는 파이프에 2KB를 써 두고 1KB만 읽으면 다음 `epoll_wait`가 데이터가 남았는데도 멈출 수 있다. 그래서 엣지 트리거는 논블로킹 fd를 쓰고 `EAGAIN`이 나올 때까지 읽어야 한다.

자바의 `Selector`는 레벨 트리거처럼 동작한다. 덜 읽어도 다음 `select()`에서 다시 알려 주므로 편하다. 대신 쓸 것이 없는데 `OP_WRITE`를 등록해 두면 송신 버퍼에 자리가 있는 한 계속 깨어나 CPU를 100% 쓴다(4장).

### 이벤트 루프의 규칙

1. **루프 안에서 절대 막히지 않는다.** 디스크 읽기, DNS 조회, 긴 계산, `Thread.sleep()` 하나가 그 루프가 맡은 모든 연결을 멈춘다. AOSA는 nginx가 막히는 거의 유일한 경우로 디스크 성능 부족을 들고, 대책으로 sendfile과 AIO를 든다.
2. **연결마다 상태를 따로 들고 있다.** 스레드 스택이 대신 기억해 주지 않으므로 "어디까지 읽었고, 무엇을 써야 하는지"를 객체에 담는다. [nginx 블로그](https://blog.nginx.org/blog/inside-nginx-how-we-designed-for-performance-scale)는 worker 하나를 수십만 판의 체스를 동시에 두는 그랜드마스터에 비유한다.
3. **루프는 CPU 코어 수만큼 둔다.** nginx도 worker를 코어당 하나 두는 것을 권장한다.

### 가상 스레드는 무엇을 바꿨나

Java 21부터 가상 스레드를 정식으로 쓸 수 있다. [Oracle 문서](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)에 따르면 가상 스레드가 블로킹 I/O를 하면 캐리어 스레드(실제 OS 스레드)에서 내려오고, 캐리어는 다른 가상 스레드를 실행한다.

즉 코드는 연결당 스레드처럼 쓰고, JDK가 그 아래에서 이벤트 루프 비슷한 일을 대신한다. 이것이 "가상 스레드가 있는데 왜 NIO를 직접 짜는가"라는 면접 질문에 대한 답의 출발점이다. 직접 짜 봐야 가상 스레드가 무엇을 숨겨 주는지 설명할 수 있다.

주의할 점이 두 가지 있다.

- **피닝**: Java 21 문서는 `synchronized` 블록 안이나 native 메서드 안에서 막히면 가상 스레드가 캐리어를 붙잡는다고 적는다. [Java 24 문서](https://docs.oracle.com/en/java/javase/24/core/virtual-threads.html)에서는 `synchronized`가 이 목록에서 빠지고 native 메서드와 foreign function만 남았다.
- **풀링 금지**: 가상 스레드는 귀하지 않으니 풀에 담아 재사용하지 말라고 문서가 직접 적는다. 동시 실행 수를 제한하고 싶다면 세마포어를 쓴다.

## 4장 자바로 옮기기

1단계는 `ServerSocket`과 스레드로, 3단계는 `Selector`와 `ByteBuffer`로 만든다. 두 방식의 차이는 "연결 상태를 누가 기억하는가"다. 스레드 방식에서는 스레드 스택이 기억하고, 이벤트 루프에서는 내가 만든 객체가 기억한다.

이 장은 API와 함정만 다룬다. 파서, 이벤트 루프, 프록시 중계 코드는 직접 짠다. 직접 짜야 면접에서 설명할 수 있다.

### 1단계 도구: ServerSocket과 스레드

- `new ServerSocket(8080)`의 완성 연결 큐 길이는 50이다. 큐가 차면 새 연결은 거부된다([Javadoc](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/net/ServerSocket.html)). `ServerSocket(port, backlog)`로 바꿀 수 있지만 OS 상한(`somaxconn`)을 넘지는 못한다.
- 플랫폼 스레드 하나는 스택 공간을 예약한다. `-Xss` 기본값은 Linux/x64와 macOS/x64가 1024KB, Linux/Aarch64와 macOS/Aarch64가 2048KB다([java 명령 문서](https://docs.oracle.com/en/java/javase/21/docs/specs/man/java.html)). 예약하는 크기일 뿐 실제로 쓰는 물리 메모리는 더 작다. 그래서 메모리는 프로세스 RSS로 잰다.
- 가상 스레드 비교군은 스레드를 만드는 한 줄만 바꾼다. `Thread.ofPlatform()`을 `Thread.ofVirtual()`로 바꾸면 나머지 코드는 같다. 같은 코드로 두 방식을 비교할 수 있다는 점이 1단계 실험의 장점이다.

### 가상 스레드 아래에서 일어나는 일

[inside.java의 해설](https://inside.java/2021/05/10/networking-io-with-virtual-threads/)에 따르면, 가상 스레드에서 쓰는 블로킹 소켓 API는 내부에서 소켓을 논블로킹 모드로 바꾼다. 읽을 데이터가 없으면 소켓을 JVM 전역 Poller에 등록하고 가상 스레드를 멈춰(park) 둔다. 소켓이 준비되면 가상 스레드를 깨워 같은 작업을 다시 시도한다.

Poller는 리눅스에서 epoll, 맥에서 kqueue를 쓴다. 3단계에서 직접 만들 구조를 JDK가 이미 안에 갖고 있는 셈이다. 이 글은 2021년 JDK 17 초기 빌드 기준이므로 세부 구현은 지금 버전과 다를 수 있다.

### 톰캣은 이미 연결과 스레드를 나눠 쓴다

스프링 부트 내장 톰캣의 기본 커넥터는 NIO 기반이다. 기본값을 보면 받아 두는 연결 수와 처리 스레드 수가 다르다([Tomcat 커넥터 문서](https://tomcat.apache.org/tomcat-11.0-doc/config/http.html)).

| 톰캣 설정(스프링 부트 속성) | 기본값 | 의미 |
| --- | --- | --- |
| `maxConnections` (`server.tomcat.max-connections`) | 8192 | 동시에 받아 두는 연결 수. 넘으면 OS 큐에서 기다린다 |
| `maxThreads` (`server.tomcat.threads.max`) | 200 | 요청을 처리하는 워커 스레드 수. 가상 스레드를 켜면 적용되지 않는다 |
| `acceptCount` (`server.tomcat.accept-count`) | 100 | 연결이 꽉 찼을 때 OS가 대기시키는 큐 길이. 이것마저 차면 거부되거나 시간 초과 |

요청을 처리하는 동안에는 스레드 하나가 요청 하나를 맡는다. 처리가 느려지거나 응답을 받는 클라이언트가 느리면 200개 스레드가 금방 묶인다. 6장에서 nginx의 버퍼링이 이 스레드를 어떻게 빨리 풀어 주는지 다룬다.

### 3단계 도구: Selector, Channel, SelectionKey

| API | 하는 일 | 주의할 점 |
| --- | --- | --- |
| `Selector.open()` | OS 기본 방식(epoll, kqueue)으로 셀렉터를 만든다 | 셀렉터 하나는 스레드 하나에서만 다룬다. 선택된 키 집합은 스레드 안전하지 않다 |
| `configureBlocking(false)` | 채널을 논블로킹으로 바꾼다 | `register()` 전에 해야 한다 |
| `register(selector, ops, attachment)` | 관심 이벤트를 등록하고 연결 상태 객체를 붙인다 | 붙일 수 있는 객체는 하나뿐이다 |
| `select()` | 준비된 채널이 하나 이상 생기거나, `wakeup()`이나 인터럽트가 올 때까지 기다린다 | 타임아웃 검사가 필요하면 `select(timeout)`을 쓴다 |
| `selectedKeys()` | 이번에 준비된 키 집합 | 선택 연산은 키를 넣기만 한다. 처리한 키는 직접 지워야 하고, 안 지우면 다음 바퀴에 또 처리한다 |
| `interestOps(ops)` | 관심 이벤트를 바꾼다 | `OP_WRITE`는 보낼 데이터가 남았을 때만 켠다 |
| `wakeup()` | 다른 스레드에서 `select()`를 깨운다 | 여러 번 불러도 한 번 부른 것과 같다 |

이벤트 종류는 네 가지다. `OP_ACCEPT`(새 연결을 받을 수 있음), `OP_CONNECT`(내가 건 연결이 완료됨, 프록시에서 백엔드 연결에 쓴다), `OP_READ`, `OP_WRITE`. [SelectionKey 문서](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/SelectionKey.html)는 준비 상태가 "힌트일 뿐 보장이 아니다"라고 적는다. 준비됐다는 알림을 받고도 `read()`가 0을 돌려줄 수 있다.

### ByteBuffer

버퍼에는 세 위치가 있다. `capacity`(전체 크기, 바뀌지 않음), `limit`(읽거나 쓸 수 있는 끝), `position`(다음에 읽거나 쓸 위치)이다([Buffer 문서](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/Buffer.html)).

- `flip()`: `limit`을 현재 `position`으로, `position`을 0으로 옮긴다. 채운 버퍼를 읽기 시작할 때 쓴다.
- `clear()`: `position`을 0으로, `limit`을 `capacity`로 옮긴다. 남은 데이터는 버려진다.
- `compact()`: 아직 읽지 않은 바이트를 앞으로 당기고, 그 뒤부터 이어 쓸 수 있게 한다. 요청 일부만 파싱하고 나머지를 남겨 둘 때 이것을 쓴다.
- `allocateDirect()`: 네이티브 I/O에 바로 쓰이는 버퍼를 만든다. 할당 비용이 더 크니 연결마다 새로 만들지 말고 재사용한다.

자주 나는 버그는 두 가지다. `flip()`을 빼먹으면 0바이트를 보내고, `compact()` 자리에 `clear()`를 쓰면 다음 요청의 앞부분이 사라진다.

### 연결 상태 객체

키에 붙일 연결 객체에는 이벤트 루프가 기억해야 할 것을 모두 담는다.

- 채널, 읽기 버퍼, 아직 못 보낸 데이터
- 파서의 현재 상태(2장)
- 마지막으로 데이터가 오간 시각(타임아웃 검사용, 7장)
- 프록시라면 짝이 되는 반대편 연결(6장)

### OP\_WRITE를 다루는 순서

1. 보낼 데이터가 생기면 먼저 바로 `write()`를 시도한다.
2. 다 못 보냈으면 남은 데이터를 연결 객체에 두고 `OP_WRITE`를 켠다.
3. `OP_WRITE` 알림이 오면 남은 데이터를 보낸다.
4. 다 보냈으면 `OP_WRITE`를 끈다.

4번을 빼먹으면 송신 버퍼에 자리가 있는 한 `select()`가 즉시 돌아와 CPU를 100% 쓴다. 2번을 빼먹으면 큰 응답이 끝까지 가지 않는다.

### 정적 파일: transferTo

`FileChannel.transferTo()`는 많은 OS에서 파일시스템 캐시의 데이터를 소켓으로 바로 보낸다([FileChannel 문서](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html)). 커널과 앱 사이의 복사를 건너뛰는 것으로, nginx의 `sendfile`과 같은 원리다. 한 번에 요청한 만큼 다 보내지 못할 수 있으니 반환값만큼 위치를 옮기며 반복한다. 논블로킹 소켓에서는 남은 분량을 연결 객체에 두고 `OP_WRITE`로 이어서 보낸다.

## 5장 nginx 아키텍처

nginx는 master 프로세스 하나와 worker 프로세스 여러 개로 돈다. 각 worker는 스레드 하나로 이벤트 루프를 돌리며 연결 수천 개를 처리한다([AOSA](https://aosabook.org/en/v2/nginx.html)). 3장에서 본 이벤트 루프를 프로세스 단위로 여러 벌 띄운 구조다.

### 프로세스의 역할

| 프로세스 | 하는 일 |
| --- | --- |
| master | 설정을 읽고, 포트를 열고, worker를 띄우고 감시한다. 무중단 재설정과 바이너리 교체를 맡는다 |
| worker | 연결을 받아 요청을 처리한다. 단일 스레드, 논블로킹, 이벤트 기반이다 |
| cache loader, cache manager | 디스크 캐시를 메모리 색인으로 올리고, 만료를 정리한다. 캐시를 쓸 때만 의미가 있다 |

AOSA는 CPU 위주 작업이면 worker 수를 CPU 코어 수에 맞추고, 디스크 I/O가 많으면 코어 수의 1.5\~2배를 권한다. nginx 블로그도 대부분의 경우 `worker_processes auto;`로 코어당 하나를 권한다.

### worker\_connections 계산

[nginx 문서](https://nginx.org/en/docs/ngx_core_module.html)의 기본값과 규칙은 이렇다.

- `worker_processes` 기본값은 1이다.
- `worker_connections` 기본값은 512이고, worker 하나가 동시에 열 수 있는 연결 수다. 클라이언트 연결뿐 아니라 프록시 대상 서버와의 연결도 포함한다.
- 실제 동시 연결 수는 열린 파일 수 한도를 넘을 수 없다. 한도는 `worker_rlimit_nofile`로 바꾼다.

MembershipFlow에 대입하면 다음과 같다. 공식 nginx 이미지의 기본 설정 파일에는 `worker_processes auto;`가 들어 있다. 그런데 `docker-compose.yml`은 이 파일을 우리 `nginx.conf`로 통째로 덮어쓰고, 우리 파일에는 `worker_processes`가 없다. 그래서 worker는 1개다.

1. 전체 연결 한도는 worker 1개 × 1024 = 1024개다.
2. `/api/` 요청 하나는 클라이언트 연결과 백엔드 연결을 하나씩 쓴다.
3. 그러므로 동시에 처리 중인 프록시 요청은 최대 약 512개다. 요청 없이 열려만 있는 keep-alive 클라이언트 연결과, 재사용하려고 붙잡아 둔 백엔드 연결도 이 1024개에서 빠진다.

이 숫자가 지금 트래픽에서 문제라는 뜻은 아니다. 다만 "동시 접속을 몇 명까지 받나"라는 질문에 설정 근거를 들어 답할 수 있게 된다.

### 연결을 어느 worker가 받나

여러 worker가 같은 리슨 소켓을 지켜보면, 새 연결 하나에 모든 worker가 깨어나 경쟁할 수 있다. nginx의 선택지는 세 가지다.

- `accept_mutex`: worker가 돌아가며 새 연결을 받는다. 기본값은 1.11.3부터 off이고, 그 전에는 on이었다.
- `multi_accept`: 한 번 깨어났을 때 연결을 여러 개 받는다. 기본값은 off다.
- `listen ... reuseport`: worker마다 리슨 소켓을 따로 만들고, 커널이 연결을 나눠 준다(1.9.1부터).

직접 만드는 서버에서는 이렇게 대응한다. 3단계에서 셀렉터 여러 개를 쓸 때는 accept 전용 스레드가 연결을 받아 worker 셀렉터에 차례로 넘기는 방식이 가장 단순하다.

### 무중단 재설정

`nginx -s reload`는 master에 SIGHUP 신호를 보낸다. master는 새 설정으로 worker를 새로 띄우고, 기존 worker에게는 처리 중인 연결을 마치고 끝내라고 알린다([nginx 블로그](https://blog.nginx.org/blog/inside-nginx-how-we-designed-for-performance-scale)). 리슨 소켓은 master가 들고 있으므로 재설정 중에도 새 연결이 거부되지 않는다.

바이너리 교체도 같은 원리다. 새 master가 기존 master와 나란히 떠서 리슨 소켓을 공유한다.

### 정적 파일과 sendfile

정적 파일은 `sendfile`로 보낸다. 4장의 `transferTo()`와 같은 원리로, 커널과 앱 사이의 복사를 건너뛴다. 공식 이미지의 기본 설정은 `sendfile on;`이다. MembershipFlow 설정은 이 파일을 덮어쓰므로 sendfile 설정이 없다. 다만 이 서버는 Let’s Encrypt 인증 파일 말고는 정적 파일을 직접 보내지 않는다.

### 메모리

AOSA는 nginx가 유휴 keep-alive 연결 하나에 550바이트를 쓴다고 적는다. 연결 하나가 fd 하나와 작은 상태 구조체일 뿐이기 때문이다. 내 구현에서는 연결 객체, 읽기 버퍼, 파서 상태가 그 자리에 해당한다. 버퍼를 연결마다 크게 잡으면 이 장점이 사라진다.

## 6장 리버스 프록시

리버스 프록시는 연결 두 개를 이어 붙이는 일이다. 클라이언트와 프록시 사이, 프록시와 백엔드 사이다. 어려운 부분은 두 연결의 속도가 다를 때, 그리고 한쪽이 실패할 때다.

### 요청 하나가 지나가는 길

1. 클라이언트 요청을 받는다. 2장의 파서로 요청의 끝을 찾는다.
2. 헤더를 고친다. hop-by-hop 헤더를 지우고 `Host`, `X-Forwarded-For` 등을 넣는다.
3. 백엔드 연결을 얻는다. 새로 열거나(`OP_CONNECT`) 재사용 풀에서 꺼낸다.
4. 요청을 백엔드에 쓴다.
5. 백엔드 응답을 읽어 클라이언트에 쓴다. 응답도 2장의 규칙으로 끝을 찾는다.
6. 끝나면 클라이언트 연결은 다음 요청을 기다리고, 백엔드 연결은 풀에 돌려놓거나 닫는다.

이벤트 루프에서는 이 여섯 단계가 한꺼번에 일어나지 않는다. 두 연결 객체가 서로를 참조하고, 각자의 이벤트가 올 때마다 한 칸씩 진행한다.

### 헤더 다루기

- **Host**: nginx는 기본으로 원래 요청의 `Host`를 넘기지 않고 `proxy_pass`에 쓴 이름(`$proxy_host`)으로 바꾼다. MembershipFlow 설정에 `proxy_set_header Host $host;`가 있는 이유다.
- **X-Forwarded-For**: RFC 표준이 아닌 관례 헤더다. `$proxy_add_x_forwarded_for`는 들어온 값 뒤에 클라이언트 IP를 붙인다. 클라이언트가 이 헤더를 지어내 보낼 수 있으므로, 백엔드는 내 프록시가 붙인 맨 오른쪽 값만 믿어야 한다. 표준 헤더로는 RFC 7239의 `Forwarded`가 있다.
- **X-Forwarded-Proto**: 클라이언트가 HTTPS로 들어왔다는 사실을 백엔드에 알린다. TLS는 nginx에서 끝나고 백엔드는 HTTP로 받기 때문에, 이 헤더가 없으면 스프링이 만드는 리다이렉트 주소가 http가 된다.
- **hop-by-hop**: 2장에서 본 `Connection`, `Keep-Alive`, `Upgrade` 등은 지우고 다시 쓴다.

### 버퍼링과 백프레셔

백엔드와 프록시는 같은 데이터센터에 있어 빠르고, 클라이언트는 모바일 망에 있어 느릴 수 있다. 이 속도 차이를 누가 감당하는지가 `proxy_buffering`이다([nginx 프록시 모듈](https://nginx.org/en/docs/http/ngx_http_proxy_module.html)).

| `proxy_buffering` | 동작 | 느린 클라이언트가 있을 때 백엔드는 |
| --- | --- | --- |
| on(기본) | 백엔드 응답을 최대한 빨리 받아 메모리 버퍼에 담고, 넘치면 임시 파일에 쓴다 | 응답을 다 넘기는 즉시 끝난다. 톰캣 스레드가 빨리 풀린다 |
| off | 받는 대로 클라이언트에 동기적으로 넘긴다 | 클라이언트 속도에 맞춰 느려진다. 스트리밍 응답에는 이쪽이 필요하다 |

기본 버퍼는 `proxy_buffer_size 4k|8k`와 `proxy_buffers 8 4k|8k`이고, 임시 파일은 최대 `proxy_max_temp_file_size 1024m`까지 쓴다. 머리말의 네 번째 질문에 대한 답은 이렇다. 버퍼링이 켜져 있으면 톰캣 스레드는 클라이언트 속도와 상관없이 응답을 nginx에 넘기는 순간 풀린다.

내 프록시에서는 메모리 상한을 정하고 백프레셔를 건다.

1. 연결마다 "클라이언트에 아직 못 보낸 데이터"의 상한을 정한다. 예를 들어 64KB다.
2. 상한을 넘으면 백엔드 채널의 `OP_READ`를 끈다. 프록시가 읽지 않으면 TCP 흐름 제어 때문에 백엔드의 송신도 멈춘다(1장).
3. 클라이언트 쪽으로 보내서 상한 아래로 내려가면 `OP_READ`를 다시 켠다.

상한 없이 다 받아 두면 느린 클라이언트 몇 명이 프록시 메모리를 다 쓴다. 백프레셔만 걸면 백엔드 스레드가 클라이언트 속도에 묶인다. nginx는 메모리 버퍼와 디스크 임시 파일로 이 둘 사이를 절충한다.

### 타임아웃과 502, 504

| 설정 | 기본값 | 재는 구간 | 넘으면 |
| --- | --- | --- | --- |
| `client_header_timeout` | 60s | 클라이언트 요청 헤더를 다 받을 때까지 | 408 |
| `client_body_timeout` | 60s | 요청 본문의 연속된 두 읽기 사이 | 408 |
| `proxy_connect_timeout` | 60s | 백엔드 연결 수립 | 504 |
| `proxy_send_timeout` | 60s | 백엔드에 요청을 쓰는 연속된 두 쓰기 사이 | 연결 종료 |
| `proxy_read_timeout` | 60s | 백엔드 응답의 연속된 두 읽기 사이 | 504 |
| `send_timeout` | 60s | 클라이언트에 응답을 쓰는 연속된 두 쓰기 사이 | 연결 종료 |
| `keepalive_timeout` | 75s | 요청 없이 열려 있는 클라이언트 연결 | 연결 종료 |

`proxy_read_timeout`은 전체 응답 시간이 아니라 "두 번의 읽기 사이 간격"이다. 30초마다 1바이트씩 보내는 응답은 10분이 걸려도 끊기지 않는다.

502와 504는 둘 다 "프록시가 백엔드 때문에 실패했다"는 뜻이지만 원인이 다르다.

- **502 Bad Gateway**: 백엔드로부터 잘못된 응답을 받았다. 연결 거부, 응답 도중 끊김, 형식이 깨진 응답이 여기에 속한다.
- **504 Gateway Timeout**: 백엔드로부터 제때 응답을 받지 못했다.

머리말의 세 번째 질문에 대한 답은 이렇다. 백엔드가 60초 동안 한 바이트도 보내지 않으면, nginx는 클라이언트에 504를 보내고 백엔드 연결을 닫는다. 스프링은 이 사실을 모른 채 처리를 계속하다가, 응답을 쓸 때에야 연결이 끊겼다는 예외를 만난다. 결제 같은 작업은 끝까지 실행될 수 있고, 사용자는 실패 화면을 본다. 이 문제는 7장에서 다룬다.

### 업스트림 연결 재사용

백엔드 연결을 요청마다 새로 열면 handshake 비용과 TIME\_WAIT가 쌓인다(1장). nginx의 기본값은 1.29.7에서 바뀌었다([변경 기록](https://nginx.org/en/CHANGES), [upstream 모듈](https://nginx.org/en/docs/http/ngx_http_upstream_module.html)).

| 버전 | `proxy_http_version` 기본값 | 백엔드 연결 | 재사용하려면 |
| --- | --- | --- | --- |
| 1.29.7 이전 | 1.0 | `Connection: close`를 보내 요청마다 새로 연다 | upstream에 `keepalive`, `proxy_http_version 1.1;`, `proxy_set_header Connection "";`를 모두 설정한다 |
| 1.29.7 이후(2026년 3월 24일 출시) | 1.1 | 기본으로 재사용한다. worker당 유휴 연결 32개를 남기고, location끼리는 공유하지 않는다(`keepalive 32 local`) | 설정 불필요 |

MembershipFlow는 `nginx:alpine` 태그를 쓴다. 2026년 12월에 이 태그로 받은 이미지는 1.31.11이다. 운영 서버가 어느 버전을 돌리는지는 아직 확인하지 않았고, `docker exec <nginx 컨테이너> nginx -v`로 확인한다. 같은 설정 파일이 이미지를 다시 받는 시점에 따라 다르게 동작한다는 뜻이고, 이것이 이미지 태그를 버전으로 고정해야 하는 이유다.

재사용할 때는 백엔드의 유휴 타임아웃을 프록시보다 길게 둔다. 프록시가 재사용하려는 순간 백엔드가 먼저 연결을 닫으면 그 요청은 502가 될 수 있다. nginx upstream의 `keepalive_timeout` 기본값은 60s이고, 톰캣의 `keepAliveTimeout`는 따로 지정하지 않으면 `connectionTimeout` 기본값인 60000ms를 쓴다. 둘이 같으므로 경계에서 어긋날 수 있다.

내 프록시의 연결 풀은 이렇게 만든다.

- 백엔드 주소마다 유휴 연결 큐를 둔다.
- 응답을 끝까지 읽은 연결만 돌려놓는다. 그러려면 2장의 규칙으로 응답 본문의 끝을 정확히 알아야 한다.
- `Connection: close` 응답을 받은 연결은 닫는다.
- 꺼낼 때 연결이 이미 닫혔는지 확인하고, 유휴 시간이 너무 긴 연결은 버린다.

### WebSocket(Upgrade)

WebSocket은 HTTP로 시작해서 HTTP가 아닌 것으로 바뀐다. 클라이언트가 `Upgrade: websocket`과 `Connection: Upgrade`를 보내고 백엔드가 101로 답하면, 그 뒤로는 양방향 바이트 터널이다. 프록시는 파싱을 멈추고 양쪽 바이트를 그대로 복사한다.

[nginx WebSocket 문서](https://nginx.org/en/docs/http/websocket.html)는 `Upgrade`가 hop-by-hop 헤더라서 클라이언트에서 백엔드로 전달되지 않는다고 적는다. 또 백엔드가 60초 동안 데이터를 보내지 않으면 연결을 닫는다. MembershipFlow의 `/ws`에 `proxy_read_timeout 3600s;`가 있는 이유가 이것이다.

## 7장 장애와 보안

프록시는 실패를 숨기기도 하고 키우기도 한다. 재시도는 장애를 가려 주지만 중복 실행을 만들고, 느린 클라이언트를 막지 않으면 연결 한도 자체가 공격 대상이 된다.

### 재시도와 멱등성

RFC 9110에서 GET, HEAD, OPTIONS, TRACE는 안전한 메서드이고, 여기에 PUT과 DELETE를 더한 것이 멱등 메서드다. RFC 9112 9.3.2절은 멱등 메서드 요청은 연결이 실패한 뒤 자동으로 재시도할 수 있다고 적는다. POST는 여기에 들지 않는다.

nginx의 규칙은 이렇다([프록시 모듈](https://nginx.org/en/docs/http/ngx_http_proxy_module.html), [upstream 모듈](https://nginx.org/en/docs/http/ngx_http_upstream_module.html)).

- `proxy_next_upstream` 기본값은 `error timeout`이다. 연결 오류나 타임아웃이면 다음 서버로 넘긴다.
- 1.9.13부터 POST, LOCK, PATCH 같은 비멱등 요청은 이미 업스트림에 보냈다면 다음 서버로 넘기지 않는다. `non_idempotent` 옵션을 켜야만 넘긴다.
- 재시도 횟수(`proxy_next_upstream_tries`)와 시간(`proxy_next_upstream_timeout`)은 기본으로 제한이 없다.
- `max_fails 1`, `fail_timeout 10s`가 기본이다. 실패가 한 번 나면 그 서버는 10초 동안 분배 대상에서 빠진다.

위험한 경우는 6장의 504 상황에 재시도가 더해질 때다. 결제는 승인됐는데 응답이 늦게 오고, 프록시가 타임아웃으로 판단해 같은 요청을 다시 보내면 결제가 두 번 된다. 그래서 규칙을 양쪽에 둔다.

- **프록시**: 백엔드에 요청을 한 바이트라도 보냈다면 비멱등 요청은 재시도하지 않는다. 연결 수립 단계에서 실패했다면 요청이 전달되지 않았으므로 재시도해도 안전하다.
- **서버**: 클라이언트가 멱등키를 보내고, 서버는 DB 유니크 제약으로 같은 키를 한 번만 처리한다. 프록시 규칙만으로는 클라이언트의 재시도를 막지 못한다.

### 느린 클라이언트 공격(Slowloris)

헤더를 몇 초에 한 줄씩 보내며 연결을 오래 붙잡는 공격이다. 연결당 스레드 서버에서는 스레드가, 이벤트 루프 서버에서는 연결 한도가 먼저 바닥난다.

nginx의 `client_header_timeout`(기본 60s)은 헤더 전체를 그 시간 안에 받지 못하면 408로 끝낸다([core 모듈](https://nginx.org/en/docs/http/ngx_http_core_module.html)). "마지막 바이트 이후 경과 시간"만 보면 1바이트씩 꾸준히 보내는 공격을 막지 못하므로, 헤더에는 절대 기한을 두는 것이 핵심이다.

내 구현에서는 이렇게 한다.

1. 연결 객체에 요청 시작 시각과 마지막 활동 시각을 적는다.
2. `select(timeout)`으로 주기적으로 깨어나 기한이 지난 연결을 닫는다.
3. 연결이 많아지면 매번 전부 훑지 말고 만료 시각 순으로 정렬된 구조(우선순위 큐 등)에서 앞부분만 확인한다.

IP당 연결 수 제한도 방어 수단이다. nginx에서는 `limit_conn` 모듈이 이 일을 한다.

### 경로 탈출

정적 파일 서버에 `GET /../../etc/passwd`나 인코딩한 `%2e%2e%2f`를 보내 루트 밖 파일을 읽으려는 공격이다. 순서가 중요하다.

1. 퍼센트 인코딩을 먼저 푼다. 풀기 전에 검사하면 `%2e%2e`가 통과한다.
2. NUL 문자가 있으면 거부한다.
3. 루트 경로에 이어 붙이고 `normalize()`한다.
4. 결과가 여전히 루트로 시작하는지 `startsWith(root)`로 확인한다.
5. 심볼릭 링크까지 막으려면 `toRealPath()`로 다시 확인한다.

### 크기 제한

요청줄, 헤더 크기, 헤더 개수, 본문 크기에 모두 상한을 둔다. nginx의 `client_max_body_size` 기본값은 1m이고, 넘으면 413을 돌려준다. `Content-Length`가 상한보다 크면 본문을 읽기 전에 거절하고, chunked 본문은 누적 크기로 검사한다.

### 이 장의 실험

저장소의 `fake-payment`는 설정으로 지연(`min-delay-ms`, `max-delay-ms`), 실패율(`failure-rate`), "승인 후 응답 지연"(`hang-rate`, `hang-ms`)을 만들 수 있다. 같은 주문으로 두 번 요청하면 실제로 두 번 결제하고, `GET /payments/{orderId}`로 결제 건수를 볼 수 있다.

| 실험 | 조건 | 확인할 것 |
| --- | --- | --- |
| 승인됐는데 실패로 아는 상태 | `hang-rate 1.0`, `hang-ms`를 프록시 읽기 타임아웃보다 길게 | 클라이언트는 504, 결제 기록은 1건 |
| 재시도에 의한 중복 결제 | 위 조건에서 POST 재시도를 켜기 | 결제 기록 2건. 재시도를 끄면 1건 |
| Slowloris | 연결 수백 개가 1초에 1바이트씩 헤더 전송 | 헤더 기한 적용 전후로 정상 요청의 성공률과 지연 |
| 경로 탈출 | `..`, `%2e%2e%2f`, 절대 경로, 심볼릭 링크 등 요청 모음 | 모두 403 또는 404 |

## 8장 측정

측정의 목적은 "빠르다"를 보이는 것이 아니라 어디서 왜 느린지를 숫자로 설명하는 것이다. 같은 조건에서 한 번에 하나만 바꾸고, 부하 생성기가 만드는 착시를 피한다.

### 도구

- **wrk**: `wrk -t12 -c400 -d30s http://127.0.0.1:8080/index.html`은 스레드 12개로 연결 400개를 열어 두고 30초 동안 요청을 보낸다. 연결은 스레드마다 c/t개씩 나눠 맡는다. `--latency`는 지연 분포를, `--timeout`은 시간 초과 기준을 정한다([wrk](https://github.com/wg/wrk)).
- **wrk2**: 처리량을 고정하고 지연을 잰다(`-R`, 기본 1000). [wrk2 문서](https://github.com/giltene/wrk2)에 따르면 wrk 방식은 서버가 느려지면 부하 생성기가 요청을 덜 보내서 느린 구간이 측정에서 빠진다. 이것이 coordinated omission이다. wrk2는 "보냈어야 할 시각"부터 지연을 재고 HdrHistogram을 쓴다. 정밀도는 약 ±1ms이고, `--u_latency`로 보정 전 값과 비교할 수 있다.
- **직접 만드는 클라이언트**: wrk는 요청을 계속 보내므로 "연결만 열고 아무것도 보내지 않는" 유휴 연결 실험에는 맞지 않는다. 연결 N개를 열어 두기만 하는 클라이언트와, 응답을 일부러 천천히 읽는 클라이언트는 직접 짠다.

### 기록할 지표

| 지표 | 보는 방법 |
| --- | --- |
| 처리량(req/s) | wrk, wrk2 출력 |
| 지연 p50, p99, p99.9 | wrk2 `--latency` |
| 오류(연결 실패, 시간 초과, 5xx) | wrk 출력, 서버 로그 |
| 메모리(RSS) | `ps -o rss= -p PID`, 리눅스는 `/proc/PID/status`의 VmRSS |
| 스레드 수 | `jcmd PID Thread.print`, 리눅스는 `/proc/PID/status`의 Threads |
| 열린 fd 수 | `lsof -p PID \| wc -l` |
| 연결 상태 | 맥 `netstat -an`, 리눅스 `ss -tan` |
| GC | `-Xlog:gc` |

메모리를 비교할 때는 `-Xms`와 `-Xmx`를 같은 값으로 고정한다. 힙이 자라는 양이 결과에 섞이지 않게 하기 위해서다.

### 측정 원칙

1. 한 번에 한 변수만 바꾼다.
2. 부하 생성기와 서버가 같은 머신에 있으면 CPU를 나눠 쓴다. 분리할 수 없으면 결과에 그 사실을 적는다.
3. JIT 워밍업이 끝난 뒤에 잰다.
4. 같은 조건으로 3번 이상 돌리고 중앙값과 범위를 적는다.
5. 환경을 적는다. CPU, 메모리, OS, JDK 버전, JVM 옵션, nginx 버전, 설정 파일.
6. 실패한 실험도 기록한다. 저장소의 `docs/experiments/TEMPLATE.md` 형식을 쓴다.

### 맥과 리눅스의 차이

- 맥은 kqueue, 리눅스는 epoll을 쓴다.
- 이 맥의 `kern.ipc.somaxconn`은 128이다. 리눅스는 커널 5.4부터 4096이다. 맥에서 연결을 한꺼번에 많이 열면 이 값에 먼저 걸릴 수 있다.
- 도커 데스크톱은 맥 안의 리눅스 VM에서 컨테이너를 돌린다. 맥 호스트와 컨테이너 사이에 가상화 네트워크가 끼어 숫자가 왜곡된다.

그래서 맥은 기능 확인용으로 쓰고, 최종 비교는 리눅스(EC2 등)에서 한다.

### 비교 실험 설계

9장 1단계와 3단계의 핵심 실험이다. 같은 머신, 같은 힙, 같은 정적 파일로 네 서버를 비교한다.

| 서버 | 무엇을 확인하나 |
| --- | --- |
| 플랫폼 스레드 서버 | 연결당 스레드의 비용 |
| 가상 스레드 서버 | 코드는 같고 스레드만 바꿨을 때의 차이 |
| 내 이벤트 루프 | 직접 만든 멀티플렉싱의 비용 |
| nginx | 기준선 |

| 시나리오 | 조건 | 기록 |
| --- | --- | --- |
| A. 유휴 연결 | 연결 1천, 5천, 1만 개를 열어 두기만 한다 | 메모리, 스레드 수, fd 수, 그 상태에서 정상 요청의 p99 |
| B. 고정 처리량 | wrk2로 같은 req/s를 보낸다 | p50, p99, p99.9, 오류 |
| C. 최대 처리량 | wrk로 연결 수를 늘려 간다 | 처리량이 꺾이는 지점, 그때의 CPU |

결과를 예측해 두지 않는다. nginx보다 느린 것은 당연하고, 어느 시나리오에서 얼마나, 왜 느린지 설명하는 것이 목표다.

## 9장 구현 로드맵

작업 순서는 5단계다. 1\~4단계와 8장의 측정까지 끝나면 이력서에 쓸 수 있고, 5단계까지 하면 면접에서 설명할 거리가 충분하다. 파서, 이벤트 루프, 프록시 중계 코드는 직접 짠다.

| 단계 | 만들 것 | 먼저 읽을 장 | 통과 기준 |
| --- | --- | --- | --- |
| 1 | 연결당 스레드 정적 파일 서버 | 1장, 4장, 7장 경로 탈출 | `curl -i http://localhost:8080/`에 `www/index.html`이 오고, 브라우저에 이미지까지 뜬다. 경로 탈출 요청은 모두 거부된다 |
| 2 | HTTP/1.1 상태 머신 파서 | 2장 | 정상 요청을 모든 위치에서 둘로 쪼개 보내도 같은 결과가 나온다. 붙여 보낸 요청 두 개가 두 개로 파싱된다 |
| 3 | Selector 이벤트 루프 | 3장, 4장, 5장 | 1단계와 같은 조건으로 8장 시나리오 A를 돌려 비교표를 채운다 |
| 4 | 리버스 프록시 | 6장, 7장 | 스프링 앱이 프록시를 거쳐 정상 동작하고, 6장과 7장의 실험을 재현한다 |
| 5 | 업스트림 연결 재사용 | 1장, 6장 | 새 연결과 재사용을 처리량, p99, TIME\_WAIT 수로 비교한다 |

### 1단계: 연결당 스레드 서버

- `proxy` 모듈의 `Main.java`에서 시작한다. 포트는 8080, 파일은 `proxy/www` 아래에 있다.
- 플랫폼 스레드로 먼저 만들고, 스레드를 만드는 한 줄만 바꿔 가상 스레드 버전을 만든다.
- 측정: 8장 시나리오 A. 플랫폼 스레드가 어디서 무너지는지, 가상 스레드는 어떻게 다른지 기록한다.
- 커밋 단위: 정적 파일 응답, 경로 탈출 방어와 테스트, 가상 스레드 전환, 측정 기록.

### 2단계: 파서

- 요청줄, 헤더, `Content-Length`, chunked, keep-alive, 파이프라이닝, 크기 상한을 다룬다.
- `Content-Length`와 `Transfer-Encoding`이 함께 오면 400으로 답하고 연결을 닫는다.
- 파서는 소켓을 모르게 만든다. 바이트를 넣으면 "요청 완성" 또는 "더 필요함"을 돌려주는 형태면 1단계 서버와 3단계 루프에서 그대로 쓸 수 있고, 테스트도 쉽다.

### 3단계: 이벤트 루프

- 셀렉터는 CPU 코어 수만큼 두고, accept 전용 스레드가 새 연결을 차례로 나눠 준다.
- 연결마다 상태 객체를 붙이고, `OP_WRITE`는 보낼 데이터가 남았을 때만 켠다.
- `select(timeout)`으로 깨어나 헤더 기한과 유휴 기한이 지난 연결을 닫는다.
- 측정: 1단계와 같은 조건의 시나리오 A, B, C.

### 4단계: 리버스 프록시

- 백엔드는 저장소의 `fake-payment`(포트 9090)를 쓴다.
- 헤더 다시 쓰기(`Host`, `X-Forwarded-For`, `X-Forwarded-Proto`, hop-by-hop 제거)를 넣는다.
- 연결 시간 초과와 읽기 시간 초과는 504, 연결 거부와 응답 도중 끊김은 502로 답한다.
- 송신 대기 데이터에 상한을 두고, 넘으면 백엔드 쪽 `OP_READ`를 끈다.
- 실험: 느린 클라이언트로 백엔드 스레드 점유 시간과 프록시 메모리를 비교한다. `hang-rate`로 "승인됐는데 504"를 재현하고, 이미 보낸 POST는 재시도하지 않는 것을 확인한다.

### 5단계: 연결 재사용

- 백엔드 주소별 유휴 연결 큐를 만든다(6장).
- 같은 부하에서 매번 새 연결을 열 때와 재사용할 때의 처리량, p99, TIME\_WAIT 연결 수를 비교한다.

### 그다음에 할 수 있는 것

- 백엔드를 두 대로 늘리고, 실패한 서버를 일정 시간 빼는 로드밸런싱
- 설정을 다시 읽어도 진행 중인 요청이 끊기지 않는 재설정

TLS, HTTP/2, gzip은 끝까지 넣지 않는다.

## 10장 내 nginx.conf 줄별 해설

MembershipFlow의 `nginx/nginx.conf`에서 /api/와 / 경로는 타임아웃, 버퍼, 본문 크기, 백엔드 연결 재사용을 하나도 적지 않았다. 이 값들은 모두 nginx 기본값으로 동작한다. `docker-compose.yml`은 이 파일을 `/etc/nginx/nginx.conf`에 읽기 전용으로 덮어쓰고, 이미지는 버전을 고정하지 않은 `nginx:alpine`이다.

| 설정 | 하는 일 | 생략된 기본값과 영향 | 장 |
| --- | --- | --- | --- |
| `events { worker_connections 1024; }` | worker 하나가 동시에 열 수 있는 연결 수 | `worker_processes`가 없어 worker는 1개다. 백엔드 연결까지 포함하므로 동시 프록시 요청은 약 512개가 한도다 | 5장 |
| `upstream backend { server backend:8081; }`, `upstream frontend { ... }` | 백엔드 주소에 이름을 붙인다 | 서버가 하나씩이라 로드밸런싱은 없다. 1.29.7 이후라면 `keepalive 32 local`이 기본으로 켜진다 | 6장 |
| `listen 80` 서버 | ACME 인증 파일만 직접 보내고 나머지는 HTTPS로 301 | 정적 파일은 이 경로뿐이다 | 5장 |
| `www` 서버의 `return 301` | 도메인을 하나로 통일한다 | 없음 |  |
| `ssl_*` 줄 | TLS 인증서와 프로토콜, 세션 캐시 | 이 책의 범위 밖이다 |  |
| `proxy_set_header Host $host` | 원래 요청의 도메인을 넘긴다 | 없으면 `$proxy_host`(upstream 이름)가 간다 | 6장 |
| `X-Real-IP`, `X-Forwarded-For` | 클라이언트 IP를 알린다 | 백엔드는 맨 오른쪽 값만 믿어야 한다 | 6장 |
| `X-Forwarded-Proto $scheme` | HTTPS로 들어왔다는 사실을 알린다 | 없으면 스프링의 리다이렉트 주소가 http가 된다 | 6장 |
| `location /api/`, `/oauth2/`, `/login/oauth2/` | 백엔드로 보낸다 | `proxy_http_version`은 버전에 따라 1.0 또는 1.1이다. `proxy_read_timeout` 60s, `proxy_buffering` on, `client_max_body_size` 1m가 적용된다 | 6장, 7장 |
| `location /ws`의 `Upgrade`, `Connection "upgrade"` | WebSocket 핸드셰이크를 백엔드까지 전달한다 | `Upgrade`는 hop-by-hop이라 적지 않으면 전달되지 않는다 | 2장, 6장 |
| `/ws`의 `proxy_read_timeout 3600s` | 유휴 WebSocket을 1시간 유지한다 | 기본 60s이면 데이터 없는 연결이 1분 만에 끊긴다 | 6장 |
| `location /admin/`, `/actuator/` `deny all` | 외부 접근을 막는다 | 관리 기능은 내부망에서만 호출한다 |  |
| `location /` | 나머지는 프론트엔드로 보낸다 | `/api/`와 같은 기본값이 적용된다 | 6장 |

### 읽고 나서 확인할 것

- [ ] 운영 서버에서 `docker exec <nginx 컨테이너> nginx -v`로 버전을 확인한다. 1.29.7 전후에 따라 백엔드 연결 재사용 여부가 다르다. 2026년 12월에 `nginx:alpine`을 새로 받으면 1.31.11이다.
- [ ] 이미지 태그를 버전으로 고정할지 정한다. 고정하지 않으면 같은 설정 파일이 이미지를 받는 시점마다 다르게 동작한다.
- [ ] 1MB를 넘는 요청 본문이 필요한 API가 있는지 확인한다. 있다면 지금은 413이 난다.
- [ ] 60초를 넘길 수 있는 API가 있는지 확인한다. 있다면 클라이언트는 504를 받고, 스프링은 처리를 계속한다.

## 11장 면접 질문과 답의 뼈대

답은 사실, 근거, 내가 한 일 순서로 말한다. 괄호 안의 측정값 자리는 9장을 진행하며 직접 잰 값으로만 채운다. "재현했다", "비교했다"는 답은 그 실험을 실제로 끝낸 뒤에만 쓴다.

1. **epoll은 select와 무엇이 다른가?**
   - select는 호출할 때마다 감시할 fd 전체를 넘기고 커널이 전부 훑는다. epoll은 관심 목록을 한 번 등록하고 준비된 fd만 돌려받는다.
   - 그래서 감시 대상이 많고 대부분 쉬고 있을 때 차이가 커진다. 자바 `Selector`는 리눅스에서 epoll, 맥에서 kqueue를 쓴다.
2. **이벤트 루프가 스레드 방식보다 항상 빠른가?**
   - 아니다. 장점은 유휴 연결이 많을 때의 메모리와 스레드 수다. 루프 안에서 막히는 작업이 하나라도 있으면 그 루프의 모든 연결이 멈춘다.
   - 근거: 유휴 연결 N개에서 메모리와 p99 비교(9장 1단계, 3단계 측정값).
3. **가상 스레드가 있는데 왜 NIO를 직접 짰나?**
   - 가상 스레드도 아래에서는 소켓을 논블로킹으로 바꾸고 epoll이나 kqueue로 기다린다. 그 구조를 직접 만들어 봐야 가상 스레드가 무엇을 대신하는지 설명할 수 있다.
   - 같은 서버를 플랫폼 스레드, 가상 스레드, 이벤트 루프로 만들어 비교했다(9장 비교표).
4. **내 서버는 nginx보다 어디서 왜 느린가?**
   - 시나리오별 차이를 숫자로 말하고(8장 측정값), 원인 후보를 프로파일러나 GC 로그로 확인한 것과 추측을 나눠 말한다.
5. **스프링 앞에 nginx를 왜 두나?**
   - TLS 종료, 경로별 라우팅, 외부 차단(`/actuator/`), 그리고 느린 클라이언트를 대신 상대해 톰캣 스레드 200개를 빨리 돌려놓는 버퍼링이다.
6. **502와 504의 차이는?**
   - 502는 백엔드가 잘못된 응답을 줬거나 연결이 거부, 중단된 경우다. 504는 제때 응답이 오지 않은 경우다. 내 프록시에서는 연결 거부를 502, 읽기 시간 초과를 504로 답하게 만들었다.
7. **프록시가 POST를 재시도하면 어떻게 되나?**
   - 백엔드는 처리했는데 응답만 늦은 경우 같은 작업이 두 번 실행된다. fake-payment의 `hang-rate`로 결제 2건을 재현했다.
   - 막는 법은 두 겳이다. 프록시는 이미 보낸 비멱등 요청을 재시도하지 않고(nginx도 1.9.13부터 기본으로 그렇다), 서버는 멱등키와 유니크 제약으로 중복을 막는다.
8. **느린 클라이언트는 톰캣에 어떤 영향을 주나?**
   - 버퍼링이 없으면 톰캣 스레드가 클라이언트가 다 받을 때까지 묶인다. `proxy_buffering on`이면 nginx가 응답을 받아 두므로 스레드가 빨리 풀린다(4단계 측정값).
9. **TCP가 바이트 스트림이라는 것이 설계에 어떤 영향을 줬나?**
   - `read()` 한 번이 요청 하나가 아니므로 파서를 상태 머신으로 만들고 연결마다 버퍼를 뒀다. 모든 분할 지점에서 같은 결과가 나오는 테스트로 확인했다.
10. **`OP_WRITE`를 항상 등록해 두면?**
    - 송신 버퍼에 자리가 있는 한 `select()`가 계속 즉시 돌아와 CPU를 100% 쓴다. 보낼 데이터가 남았을 때만 켜고 다 보내면 끈다.
11. **worker\_connections 1024면 동시에 몇 명을 받나?**
    - 우리 설정은 worker가 1개이고, 백엔드 연결도 이 수에 포함된다. 그래서 동시 프록시 요청은 약 512개가 한도이고, 열린 파일 수 한도도 함께 본다.
12. **업스트림 keepalive를 켜면 무엇이 좋아지고 무엇을 조심하나?**
    - handshake와 TIME\_WAIT가 줄어든다(5단계 측정값). 백엔드의 유휴 타임아웃이 프록시보다 짧으면 재사용 순간 502가 날 수 있다. nginx는 1.29.7부터 이것을 기본으로 켠다.
13. **Slowloris는 어떻게 막나?**
    - 헤더 전체에 절대 기한을 두고(nginx의 `client_header_timeout`과 같은 방식), IP당 연결 수를 제한한다. 적용 전후 정상 요청 성공률을 비교했다(7장 실험 측정값).

## 부록: 참고 자료

이 책을 쓰며 열어 본 문서다. 기본값과 버전은 2026년 12월 21일 조회 기준이다.

### nginx

- [Core functionality](https://nginx.org/en/docs/ngx_core_module.html): `worker_processes`, `worker_connections`, `accept_mutex`
- [Connection processing methods](https://nginx.org/en/docs/events.html): select, poll, kqueue, epoll
- [ngx\_http\_core\_module](https://nginx.org/en/docs/http/ngx_http_core_module.html): keep-alive, 클라이언트 타임아웃, 본문 크기, `reuseport`
- [ngx\_http\_proxy\_module](https://nginx.org/en/docs/http/ngx_http_proxy_module.html): 프록시 타임아웃, 버퍼링, 재시도
- [ngx\_http\_upstream\_module](https://nginx.org/en/docs/http/ngx_http_upstream_module.html): `keepalive`, `max_fails`, `fail_timeout`
- [WebSocket proxying](https://nginx.org/en/docs/http/websocket.html)
- [CHANGES](https://nginx.org/en/CHANGES): 1.29.7의 기본값 변경
- [The Architecture of Open Source Applications: nginx](https://aosabook.org/en/v2/nginx.html)
- [Inside NGINX: How We Designed for Performance & Scale](https://blog.nginx.org/blog/inside-nginx-how-we-designed-for-performance-scale)

### HTTP

- [RFC 9112 HTTP/1.1](https://www.rfc-editor.org/rfc/rfc9112.html): 메시지 형식, 본문 길이, chunked, 지속 연결
- [RFC 9110 HTTP Semantics](https://www.rfc-editor.org/rfc/rfc9110.html): `Connection` 헤더, 멱등 메서드, 상태 코드

### OS

- [epoll(7)](https://man7.org/linux/man-pages/man7/epoll.7.html)
- [listen(2)](https://man7.org/linux/man-pages/man2/listen.2.html): backlog, `somaxconn`
- [The C10K problem](http://www.kegel.com/c10k.html)

### Java와 스프링

- [Virtual Threads, Java 21](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html), [Java 24](https://docs.oracle.com/en/java/javase/24/core/virtual-threads.html)
- [Networking I/O with Virtual Threads, Under the hood](https://inside.java/2021/05/10/networking-io-with-virtual-threads/)
- [Selector](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/Selector.html), [SelectionKey](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/SelectionKey.html), [Buffer](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/Buffer.html), [FileChannel](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html), [ServerSocket](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/net/ServerSocket.html)
- [java 명령](https://docs.oracle.com/en/java/javase/21/docs/specs/man/java.html): `-Xss`
- [Tomcat HTTP Connector](https://tomcat.apache.org/tomcat-11.0-doc/config/http.html)
- [Spring Boot Application Properties](https://docs.spring.io/spring-boot/appendix/application-properties/index.html)

### 측정

- [wrk](https://github.com/wg/wrk)
- [wrk2](https://github.com/giltene/wrk2)
