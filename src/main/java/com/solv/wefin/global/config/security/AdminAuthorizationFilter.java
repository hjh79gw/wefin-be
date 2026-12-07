package com.solv.wefin.global.config.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.solv.wefin.domain.admin.service.AdminAuthorizationService;
import com.solv.wefin.global.common.ApiResponse;
import com.solv.wefin.global.error.BusinessException;
import com.solv.wefin.global.error.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class AdminAuthorizationFilter extends OncePerRequestFilter {

    private static final String ADMIN_PATH_PREFIX = "/api/admin";

    private final ObjectProvider<AdminAuthorizationService> adminAuthorizationServiceProvider;
    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!isAdminPath(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UUID userId)) {
            // 토큰이 만료·위조된 경우 다른 경로(JwtAuthenticationEntryPoint)와 같은 오류 코드를 돌려준다
            boolean invalidToken = "INVALID_TOKEN".equals(request.getAttribute("authException"));
            writeError(response, invalidToken ? ErrorCode.AUTH_INVALID_TOKEN : ErrorCode.AUTH_UNAUTHORIZED);
            return;
        }

        AdminAuthorizationService adminAuthorizationService = adminAuthorizationServiceProvider.getIfAvailable();
        if (adminAuthorizationService == null) {
            writeError(response, ErrorCode.AUTH_UNAUTHORIZED);
            return;
        }

        try {
            adminAuthorizationService.requireAdmin(userId);

        } catch (BusinessException e) {
            writeError(response, e.getErrorCode());
            return;
        }

        filterChain.doFilter(request, response);
    }

    private boolean isAdminPath(HttpServletRequest request) {
        // 디코딩한 경로로 비교한다. getRequestURI()는 %61dmin 같은 인코딩을 그대로 돌려줘 검사를 비켜 갈 수 있다
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        return path.equals(ADMIN_PATH_PREFIX)
                || path.startsWith(ADMIN_PATH_PREFIX + "/");
    }

    private void writeError(HttpServletResponse response, ErrorCode errorCode) throws IOException {
        response.setStatus(errorCode.getStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.error(errorCode)));
    }
}
