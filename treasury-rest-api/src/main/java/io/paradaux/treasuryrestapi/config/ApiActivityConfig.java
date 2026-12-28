package io.paradaux.treasuryrestapi.config;

import io.paradaux.treasuryrestapi.service.ApiActivityRecorder;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Feeds {@link ApiActivityRecorder} once each request has finished. Registered ahead of the
 * other interceptors so requests they refuse (rate limit, acting player) are seen too.
 */
@Configuration
public class ApiActivityConfig implements WebMvcConfigurer {

    private final ObjectProvider<ApiActivityRecorder> recorder;

    public ApiActivityConfig(ObjectProvider<ApiActivityRecorder> recorder) {
        this.recorder = recorder;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        ApiActivityRecorder activity = recorder.getIfAvailable();
        if (activity == null) return;
        registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public void afterCompletion(
                            HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
                        if (!(handler instanceof HandlerMethod)
                                || request.getDispatcherType() == DispatcherType.ERROR) return;
                        try {
                            activity.countAddress();
                        } catch (RuntimeException e) {
                            org.slf4j.LoggerFactory.getLogger(ApiActivityConfig.class)
                                    .warn("API address could not be counted: {}", e.toString());
                        }
                        String method = request.getMethod();
                        if (method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS")) return;
                        int status = response.getStatus();
                        activity.recordChange(ex != null && status < 400 ? 500 : status);
                    }
                })
                .order(Ordered.HIGHEST_PRECEDENCE);
    }
}
