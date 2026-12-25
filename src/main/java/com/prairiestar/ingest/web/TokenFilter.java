package com.prairiestar.ingest.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Every path needs a token unless it is listed here. */
@Component
@Order(2)
public class TokenFilter extends OncePerRequestFilter {

    private static final Set<String> PUBLIC = Set.of("/", "/healthz", "/readyz");
    private static final String BEARER = "Bearer ";
    private static final String BASIC = "Basic ";
    private static final String STATUS_PAGE = "/admin";

    private final TokenRegistry tokens;

    public TokenFilter(TokenRegistry tokens) {
        this.tokens = tokens;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return PUBLIC.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Browsers cannot send a bearer token, so the status page also takes the token as a sign-in password.
        // Only that page: a browser repeats a saved password on its own, which is unsafe for routes that write.
        boolean statusPage = STATUS_PAGE.equals(request.getRequestURI());
        String header = request.getHeader("Authorization");
        Optional<Caller> caller = Optional.empty();
        if (header != null && header.startsWith(BEARER)) {
            caller = tokens.find(header.substring(BEARER.length()).trim());
        } else if (header != null && header.startsWith(BASIC) && statusPage) {
            caller = tokens.find(password(header.substring(BASIC.length()).trim()));
        }
        response.setHeader("Cache-Control", "no-store");
        if (caller.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setHeader("WWW-Authenticate", statusPage ? "Basic realm=\"status\"" : "Bearer");
            response.setContentType("application/problem+json");
            response.getWriter().write("{\"title\":\"Unauthorized\",\"status\":401,\"detail\":\"Valid bearer token required\"}");
            return;
        }
        request.setAttribute(Caller.ATTRIBUTE, caller.get());
        chain.doFilter(request, response);
    }

    private static String password(String credentials) {
        try {
            String decoded = new String(Base64.getDecoder().decode(credentials), StandardCharsets.UTF_8);
            return decoded.substring(decoded.indexOf(':') + 1);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }
}
