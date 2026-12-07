package com.solv.wefin.integration;

import com.solv.wefin.common.IntegrationTestBase;
import com.solv.wefin.domain.auth.entity.User;
import com.solv.wefin.domain.auth.entity.UserRole;
import com.solv.wefin.domain.auth.repository.UserRepository;
import com.solv.wefin.global.config.security.JwtProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 실제 시큐리티 필터 체인(JWT 필터 → 관리자 필터)을 거쳐 /api/admin/** 접근 규칙을 확인한다.
 * test 프로필에서는 배치용 관리자 컨트롤러가 등록되지 않으므로,
 * 그 경로는 "필터를 통과했는지"를 401·403이 아닌 응답으로 판단한다.
 */
@AutoConfigureMockMvc
class AdminApiSecurityIntegrationTest extends IntegrationTestBase {

    private static final String BATCH_PATH = "/api/admin/news/collect";
    private static final String ACCOUNTS_PATH = "/api/admin/accounts";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtProvider jwtProvider;

    @Test
    @DisplayName("토큰 없이 관리자 경로를 부르면 401")
    void admin_path_without_token_returns_401() throws Exception {
        mockMvc.perform(post(BATCH_PATH))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/batch/status"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(ACCOUNTS_PATH))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("유효하지 않은 토큰으로 관리자 경로를 부르면 401 AUTH_INVALID_TOKEN")
    void admin_path_with_invalid_token_returns_401() throws Exception {
        mockMvc.perform(post(BATCH_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer not-a-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_INVALID_TOKEN"));
    }

    @Test
    @DisplayName("일반 유저 토큰으로 관리자 경로를 부르면 403")
    void admin_path_with_user_token_returns_403() throws Exception {
        String token = tokenOf(saveUser(UserRole.USER));

        mockMvc.perform(post(BATCH_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ADMIN_FORBIDDEN"));
        mockMvc.perform(post(ACCOUNTS_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("퍼센트 인코딩한 관리자 경로도 일반 유저는 통과하지 못한다")
    void encoded_admin_path_with_user_token_is_rejected() throws Exception {
        String token = tokenOf(saveUser(UserRole.USER));

        int status = mockMvc.perform(post(java.net.URI.create("/api/%61dmin/accounts"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn().getResponse().getStatus();

        assertThat(status).isIn(400, 403, 404);
    }

    @Test
    @DisplayName("ADMIN 토큰이면 관리자 필터를 통과한다")
    void admin_path_with_admin_token_passes_filters() throws Exception {
        String token = tokenOf(saveUser(UserRole.ADMIN));

        int batchStatus = mockMvc.perform(post(BATCH_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andReturn().getResponse().getStatus();
        int accountsStatus = mockMvc.perform(post(ACCOUNTS_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn().getResponse().getStatus();

        assertThat(batchStatus).isNotIn(401, 403);
        assertThat(accountsStatus).isNotIn(401, 403);
    }

    private User saveUser(UserRole role) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        User user = User.createNormalAccount(id + "@test.com", "t_" + id, "encoded-password");
        ReflectionTestUtils.setField(user, "role", role);
        return userRepository.saveAndFlush(user);
    }

    private String tokenOf(User user) {
        return jwtProvider.generateAccessToken(user.getUserId());
    }
}
