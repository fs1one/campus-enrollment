package dev.campus.enrollment.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.*;

class SessionAvailabilityTest {
    @Test void connectionFailuresAndWrappedTimeoutsReturnRetryableJsonWithoutDeletingCookies() throws Exception {
        for(var failure:new RuntimeException[]{new DataAccessResourceFailureException("offline"),new QueryTimeoutException("paused Redis")}){
            for(boolean wrapped:new boolean[]{false,true}){
                var filter=new SessionStoreAvailabilityConfiguration().sessionStoreAvailability(new ObjectMapper()).getFilter();
                var response=new MockHttpServletResponse();
                filter.doFilter(new MockHttpServletRequest(),response,(req,res)->{
                    if(wrapped)throw new ServletException(failure);else throw failure;
                });
                assertThat(response.getStatus()).isEqualTo(503);
                assertThat(response.getHeader("Retry-After")).isEqualTo("3");
                assertThat(response.getContentAsString()).contains("SESSION_STORE_BUSY");
                assertThat(response.getHeaders("Set-Cookie")).isEmpty();
            }
        }
    }
    @Test void unrelatedDataBugsAreNotDisguisedAsSessionOutages() {
        var filter=new SessionStoreAvailabilityConfiguration().sessionStoreAvailability(new ObjectMapper()).getFilter();
        assertThatThrownBy(()->filter.doFilter(new MockHttpServletRequest(),new MockHttpServletResponse(),(req,res)->{
            throw new DataIntegrityViolationException("unexpected data defect");
        })).isInstanceOf(DataIntegrityViolationException.class);
    }
    @Test void committedResponsesAreNotRewrittenAfterACommitFailure() throws Exception {
        var filter=new SessionStoreAvailabilityConfiguration().sessionStoreAvailability(new ObjectMapper()).getFilter();
        var response=new MockHttpServletResponse();response.flushBuffer();
        assertThatThrownBy(()->filter.doFilter(new MockHttpServletRequest(),response,(req,res)->{
            throw new QueryTimeoutException("after response commit");
        })).isInstanceOf(QueryTimeoutException.class);
    }
}
