package io.micronaut.jaxrs.servlet;

import io.micronaut.core.convert.ConversionService;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpRequestWrapper;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.http.cookie.Cookies;
import io.micronaut.http.simple.cookies.SimpleCookies;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.SecurityContext;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stub servlet request of a server that is not a servlet container, a view of the Micronaut request.
 */
class StubHttpServletRequestTest {

    private static final String SECURITY_CONTEXT = "io.micronaut.jaxrs.container.JaxRsContainerRequestContext.securityContext";

    private static HttpServletRequest stub(HttpRequest<?> request, String contextPath, Map<String, Object> attributes) {
        return (HttpServletRequest) new JaxRsStubServletRequestFactory().create(request, contextPath, attributes);
    }

    @Test
    void requestLine() {
        MutableHttpRequest<?> request = HttpRequest.GET("/ctx/items?a=1&a=2&b=3");
        HttpServletRequest servletRequest = stub(request, "/ctx", new HashMap<>());

        assertEquals("GET", servletRequest.getMethod());
        assertEquals("/ctx", servletRequest.getContextPath());
        assertEquals("/items", servletRequest.getPathInfo());
        assertEquals("", servletRequest.getServletPath());
        assertEquals("/ctx/items", servletRequest.getRequestURI());
        assertEquals("a=1&a=2&b=3", servletRequest.getQueryString());
        assertEquals("1", servletRequest.getParameter("a"));
        assertArrayEquals(new String[] {"1", "2"}, servletRequest.getParameterValues("a"));
        assertNull(servletRequest.getParameterValues("missing"));
        assertEquals(List.of("a", "b"), Collections.list(servletRequest.getParameterNames()));
        assertArrayEquals(new String[] {"3"}, servletRequest.getParameterMap().get("b"));
        assertEquals("HTTP/1.1", servletRequest.getProtocol());
        assertEquals("http", servletRequest.getScheme());
        assertFalse(servletRequest.isSecure());
        assertNull(servletRequest.getPathTranslated());
        assertEquals(DispatcherType.REQUEST, servletRequest.getDispatcherType());
        assertEquals("", servletRequest.getProtocolRequestId());
        assertNotEquals(servletRequest.getRequestId(), stub(request, "/", new HashMap<>()).getRequestId());
    }

    @Test
    void rootContextPath() {
        HttpServletRequest servletRequest = stub(HttpRequest.GET("/"), "/", new HashMap<>());
        assertEquals("", servletRequest.getContextPath());
        assertEquals("/", servletRequest.getPathInfo());
        assertNull(servletRequest.getQueryString());
    }

    @Test
    void hostHeader() {
        MutableHttpRequest<?> request = HttpRequest.GET("/items").header(HttpHeaders.HOST, "example.com:8080");
        HttpServletRequest servletRequest = stub(request, "/", new HashMap<>());
        assertEquals("example.com", servletRequest.getServerName());
        assertEquals(8080, servletRequest.getServerPort());
        assertEquals("http://example.com:8080/items", servletRequest.getRequestURL().toString());

        servletRequest = stub(HttpRequest.GET("/").header(HttpHeaders.HOST, "[::1]"), "/", new HashMap<>());
        assertEquals("[::1]", servletRequest.getServerName());
        assertEquals(80, servletRequest.getServerPort());

        servletRequest = stub(HttpRequest.GET("/").header(HttpHeaders.HOST, "example.com:port"), "/", new HashMap<>());
        // not a port: the one of the connection
        assertEquals(servletRequest.getLocalPort(), servletRequest.getServerPort());
    }

    @Test
    void absoluteUri() {
        HttpServletRequest servletRequest = stub(HttpRequest.GET("http://example.com:8081/items"), "/", new HashMap<>());
        assertEquals("http://example.com:8081/items", servletRequest.getRequestURL().toString());
    }

    @Test
    void connection() {
        MutableHttpRequest<?> request = HttpRequest.GET("/");
        HttpServletRequest servletRequest = stub(request, "/", new HashMap<>());
        assertEquals(request.getServerAddress().getHostString(), servletRequest.getServerName());
        assertEquals(request.getServerAddress().getHostString(), servletRequest.getLocalName());
        assertNotNull(servletRequest.getLocalAddr());
        assertEquals(request.getServerAddress().getPort(), servletRequest.getLocalPort());
        assertEquals(request.getServerAddress().getPort(), servletRequest.getServerPort());
        // the remote address of a request without a connection is the server address
        assertNotNull(servletRequest.getRemoteAddr());
        assertNotNull(servletRequest.getRemoteHost());
        servletRequest.getRemotePort();
    }

    @Test
    void headers() throws Exception {
        MutableHttpRequest<?> request = HttpRequest.GET("/")
            .header("X-Number", "42")
            .header("X-Many", "a")
            .header("X-Many", "b")
            .header("If-Modified-Since", "Tue, 15 Nov 1994 08:12:31 GMT")
            .header("X-Date", "not a date")
            .header(HttpHeaders.CONTENT_TYPE, "text/plain;charset=ISO-8859-1")
            .header(HttpHeaders.CONTENT_LENGTH, "12")
            .header(HttpHeaders.ACCEPT_LANGUAGE, "fr-CA");
        HttpServletRequest servletRequest = stub(request, "/", new HashMap<>());

        assertEquals(42, servletRequest.getIntHeader("X-Number"));
        assertEquals(-1, servletRequest.getIntHeader("X-Missing"));
        assertEquals(List.of("a", "b"), Collections.list(servletRequest.getHeaders("X-Many")));
        assertEquals("a", servletRequest.getHeader("X-Many"));
        assertTrue(Collections.list(servletRequest.getHeaderNames()).stream().anyMatch("X-Many"::equalsIgnoreCase));
        assertEquals(784887151000L, servletRequest.getDateHeader("If-Modified-Since"));
        assertEquals(-1, servletRequest.getDateHeader("X-Missing"));
        assertThrows(IllegalArgumentException.class, () -> servletRequest.getDateHeader("X-Date"));
        assertEquals("text/plain;charset=ISO-8859-1", servletRequest.getContentType());
        assertEquals("ISO-8859-1", servletRequest.getCharacterEncoding());
        servletRequest.setCharacterEncoding("UTF-8");
        assertEquals("UTF-8", servletRequest.getCharacterEncoding());
        assertEquals(12, servletRequest.getContentLength());
        assertEquals(12L, servletRequest.getContentLengthLong());
        assertEquals(Locale.CANADA_FRENCH, servletRequest.getLocale());
        assertEquals(List.of(Locale.CANADA_FRENCH), Collections.list(servletRequest.getLocales()));
    }

    @Test
    void withoutContentType() {
        HttpServletRequest servletRequest = stub(HttpRequest.GET("/"), "/", new HashMap<>());
        assertNull(servletRequest.getContentType());
        assertNull(servletRequest.getCharacterEncoding());
        assertEquals(Locale.getDefault(), servletRequest.getLocale());
    }

    @Test
    void cookies() {
        SimpleCookies requestCookies = new SimpleCookies(ConversionService.SHARED);
        HttpRequest<?> request = new HttpRequestWrapper<>(HttpRequest.GET("/")) {
            @Override
            public Cookies getCookies() {
                return requestCookies;
            }
        };
        assertNull(stub(request, "/", new HashMap<>()).getCookies());
        requestCookies.put("session", Cookie.of("session", "abc"));
        jakarta.servlet.http.Cookie[] cookies = stub(request, "/", new HashMap<>()).getCookies();
        assertNotNull(cookies);
        assertEquals(1, cookies.length);
        assertEquals("session", cookies[0].getName());
        assertEquals("abc", cookies[0].getValue());
    }

    @Test
    void attributes() {
        Map<String, Object> attributes = new HashMap<>();
        HttpServletRequest servletRequest = stub(HttpRequest.GET("/"), "/", attributes);
        servletRequest.setAttribute("name", "value");
        assertEquals("value", servletRequest.getAttribute("name"));
        assertEquals("value", attributes.get("name"));
        assertEquals(List.of("name"), Collections.list(servletRequest.getAttributeNames()));
        servletRequest.setAttribute("name", null);
        assertNull(servletRequest.getAttribute("name"));
        servletRequest.setAttribute("other", 1);
        servletRequest.removeAttribute("other");
        assertTrue(attributes.isEmpty());
    }

    @Test
    void security() {
        MutableHttpRequest<?> request = HttpRequest.GET("/");
        HttpServletRequest servletRequest = stub(request, "/", new HashMap<>());
        assertNull(servletRequest.getAuthType());
        assertNull(servletRequest.getUserPrincipal());
        assertNull(servletRequest.getRemoteUser());
        assertFalse(servletRequest.isUserInRole("admin"));

        Principal principal = () -> "alice";
        request.setAttribute(SECURITY_CONTEXT, new SecurityContext() {
            @Override
            public Principal getUserPrincipal() {
                return principal;
            }

            @Override
            public boolean isUserInRole(String role) {
                return role.equals("admin");
            }

            @Override
            public boolean isSecure() {
                return false;
            }

            @Override
            public String getAuthenticationScheme() {
                return SecurityContext.BASIC_AUTH;
            }
        });
        assertEquals(SecurityContext.BASIC_AUTH, servletRequest.getAuthType());
        assertEquals(principal, servletRequest.getUserPrincipal());
        assertEquals("alice", servletRequest.getRemoteUser());
        assertTrue(servletRequest.isUserInRole("admin"));
        assertFalse(servletRequest.isUserInRole("user"));
    }

    @Test
    void notAServletContainer() {
        HttpServletRequest servletRequest = stub(HttpRequest.GET("/"), "/", new HashMap<>());
        assertNull(servletRequest.getRequestDispatcher("/other"));
        assertNull(servletRequest.getSession(false));
        assertNull(servletRequest.getRequestedSessionId());
        assertFalse(servletRequest.isRequestedSessionIdValid());
        assertFalse(servletRequest.isRequestedSessionIdFromCookie());
        assertFalse(servletRequest.isRequestedSessionIdFromURL());
        assertFalse(servletRequest.isAsyncStarted());
        assertFalse(servletRequest.isAsyncSupported());
        assertThrows(UnsupportedOperationException.class, servletRequest::getInputStream);
        assertThrows(UnsupportedOperationException.class, servletRequest::getReader);
        assertThrows(UnsupportedOperationException.class, servletRequest::getServletContext);
        assertThrows(UnsupportedOperationException.class, servletRequest::getServletConnection);
        assertThrows(UnsupportedOperationException.class, () -> servletRequest.getSession(true));
        assertThrows(UnsupportedOperationException.class, servletRequest::getSession);
        assertThrows(IllegalStateException.class, servletRequest::changeSessionId);
        assertThrows(IllegalStateException.class, servletRequest::startAsync);
        assertThrows(IllegalStateException.class, () -> servletRequest.startAsync(servletRequest, null));
        assertThrows(IllegalStateException.class, servletRequest::getAsyncContext);
        assertThrows(UnsupportedOperationException.class, () -> servletRequest.authenticate(null));
        assertThrows(UnsupportedOperationException.class, () -> servletRequest.login("user", "password"));
        assertThrows(UnsupportedOperationException.class, servletRequest::logout);
        assertThrows(UnsupportedOperationException.class, servletRequest::getParts);
        assertThrows(UnsupportedOperationException.class, () -> servletRequest.getPart("part"));
        assertThrows(UnsupportedOperationException.class, () -> servletRequest.upgrade(null));
    }
}
