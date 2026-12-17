package io.github.ohhalim.proxy;

/**
 * 1단계: 연결당 스레드 1개로 동작하는 정적 파일 서버.
 *
 * <p>통과 기준: {@code curl -i http://localhost:8080/} 에 www/index.html 이 돌아오고,
 * 브라우저에서 HTML과 이미지가 모두 뜬다. 단계별 목표는 README 참고.
 *
 * <p>이 모듈의 파서, 이벤트 루프, 프록시 중계는 직접 작성한다.
 */
public final class Main {

    static final int PORT = 8080;

    private Main() {
    }

    public static void main(String[] args) {
        // TODO 1단계
        System.out.println("proxy: 아직 구현 전입니다. README의 2부 1단계부터 시작하세요.");
    }
}
