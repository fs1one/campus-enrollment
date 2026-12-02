package dev.campus.enrollment.auth;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.campus.enrollment.common.web.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="enrollment.session.store",havingValue="redis")
class SessionStoreAvailabilityConfiguration {
    @Bean FilterRegistrationBean<OncePerRequestFilter> sessionStoreAvailability(ObjectMapper json) {
        var filter=new OncePerRequestFilter() {
            @Override protected boolean shouldNotFilterAsyncDispatch(){return false;}
            @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
                    throws ServletException,IOException {
                try {chain.doFilter(request,response);}
                catch(ServletException | RuntimeException failure) {
                    if(!unavailable(failure) || response.isCommitted())throw failure;
                    response.resetBuffer();response.setStatus(503);response.setHeader("Retry-After","3");
                    response.setHeader("Cache-Control","no-store");response.setContentType("application/json;charset=UTF-8");
                    json.writeValue(response.getOutputStream(),new ErrorResponse("SESSION_STORE_BUSY",
                            "会话服务暂时不可用，请稍后重试；不要更换已提交操作的请求键"));
                }
            }
        };
        var registration=new FilterRegistrationBean<OncePerRequestFilter>(filter);
        registration.setDispatcherTypes(jakarta.servlet.DispatcherType.REQUEST,jakarta.servlet.DispatcherType.ASYNC);
        registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER-1);return registration;
    }

    private static boolean unavailable(Throwable failure) {
        // Lettuce translates a connected-but-unresponsive Redis into QueryTimeoutException.
        for(int i=0;failure!=null && i<20;i++,failure=failure.getCause())
            if(failure instanceof DataAccessResourceFailureException || failure instanceof QueryTimeoutException)return true;
        return false;
    }
}
