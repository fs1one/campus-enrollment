package dev.campus.enrollment;

import java.util.List;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;

/** Independent cookie jar and CSRF token per simulated browser; uses the real login filter. */
class TestBrowser {
    private final TestRestTemplate transport;
    private String cookie;
    private String csrf;
    TestBrowser(TestRestTemplate transport) { this.transport=transport; }
    void login(String username,String password) {
        refreshCsrf();
        var body=new LinkedMultiValueMap<String,String>();
        body.add("username",username); body.add("password",password);
        var headers=new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        var response=exchange("/api/auth/login",HttpMethod.POST,new HttpEntity<>(body,headers),JsonNode.class);
        if(response.getStatusCode()!=HttpStatus.OK) throw new AssertionError("Login failed: "+response);
        refreshCsrf();
    }
    void refreshCsrf() { csrf=getForObject("/api/auth/csrf",JsonNode.class).path("token").asText(); }
    <T> ResponseEntity<T> getForEntity(String path,Class<T> type) {
        return exchange(path,HttpMethod.GET,HttpEntity.EMPTY,type);
    }
    <T> T getForObject(String path,Class<T> type) { return getForEntity(path,type).getBody(); }
    <T> ResponseEntity<T> exchange(String path,HttpMethod method,HttpEntity<?> body,Class<T> type,Object...vars) {
        var headers=new HttpHeaders(); headers.putAll(body.getHeaders());
        if(cookie!=null) headers.set(HttpHeaders.COOKIE,cookie);
        if(csrf!=null) headers.set("X-CSRF-TOKEN",csrf);
        var response=transport.exchange(path,method,new HttpEntity<>(body.getBody(),headers),type,vars);
        List<String> cookies=response.getHeaders().get(HttpHeaders.SET_COOKIE);
        if(cookies!=null) for(var value:cookies) if(value.startsWith("SESSION=")) cookie=value.split(";",2)[0];
        return response;
    }
}
