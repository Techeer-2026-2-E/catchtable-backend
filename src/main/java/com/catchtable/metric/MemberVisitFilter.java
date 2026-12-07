package com.catchtable.metric;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

// 고객 API 요청에 회원 헤더가 있으면 그날 접속으로 남긴다. 등록 경로는 MetricFilterConfig
@RequiredArgsConstructor
public class MemberVisitFilter extends OncePerRequestFilter {

    private static final String MEMBER_ID_HEADER = "X-Member-Id";

    private final BusinessMetricRecorder recorder;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(MEMBER_ID_HEADER);
        if (header != null) {
            try {
                recorder.recordVisit(Long.parseLong(header.strip()));
            } catch (NumberFormatException ignored) {
                // 잘못된 헤더는 기록하지 않는다. 인증 오류 응답은 컨트롤러가 정한다
            }
        }
        chain.doFilter(request, response);
    }
}
