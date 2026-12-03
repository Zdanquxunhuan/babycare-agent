package com.yu.babycare;

import java.net.*;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.*;
import static org.junit.jupiter.api.Assertions.*;

public abstract class GuideHttpTestClient {
    @LocalServerPort protected int port;
    @Autowired protected ObjectMapper json;
    HttpClient browser;
    protected String token, chat;
    int version;
    @BeforeEach void init() {
        browser = HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    }
    protected HttpResponse<String> request(String method,String path,String type,String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if(token!=null) b.header("X-CSRF-TOKEN",token);
        if(type!=null) b.header("Content-Type",type);
        b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
        return browser.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    protected JsonNode ok(HttpResponse<String> res) {
        assertEquals(200,res.statusCode(),res.body());
        return json.readTree(res.body());
    }
    protected void authenticate(String user,String password) throws Exception {
        token = ok(request("GET","/api/session",null,null)).path("csrf").asString();
        assertEquals(204,request("POST","/api/session/login","application/x-www-form-urlencoded",
                "username="+user+"&password="+password).statusCode());
        token = ok(request("GET","/api/session",null,null)).path("csrf").asString();
    }
    protected void login(String user) throws Exception {
        authenticate(user,"guide-test");
        chat = ok(request("POST","/api/conversations",null,null)).path("id").asString();
        version = 0;
    }
    protected JsonNode ask(String question) throws Exception {
        var input = Map.of("messageId",UUID.randomUUID(),"version",version,"text",question);
        var view = ok(request("POST","/api/conversations/"+chat+"/messages","application/json",json.writeValueAsString(input)));
        version = view.path("version").asInt();
        return view.path("turns").path(version-1).path("reply");
    }
}
