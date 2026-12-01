package com.catchtable.metric;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// 필터를 @Component로 두면 @WebMvcTest마다 기록기 빈이 필요해져서 설정으로 등록한다
@Configuration
public class MetricFilterConfig {

    @Bean
    public FilterRegistrationBean<MemberVisitFilter> memberVisitFilter(BusinessMetricRecorder recorder) {
        FilterRegistrationBean<MemberVisitFilter> registration =
                new FilterRegistrationBean<>(new MemberVisitFilter(recorder));
        registration.addUrlPatterns("/api/user/*");
        return registration;
    }
}
