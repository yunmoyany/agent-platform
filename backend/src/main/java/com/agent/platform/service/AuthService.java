package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.UserMapper;
import com.agent.platform.security.AuthUser;
import com.agent.platform.security.JwtAuthFilter;
import com.agent.platform.security.JwtUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Map;

@Slf4j
@Service
public class AuthService {

    private final UserMapper userMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final StringRedisTemplate redisTemplate;

    /**
     * Fixed BCrypt hash used to equalize login timing when the username does not exist, so the
     * response latency does not leak whether the account exists (user-enumeration timing oracle).
     */
    private static final String DUMMY_BCRYPT_HASH =
            new BCryptPasswordEncoder().encode("dummy-nonce-for-constant-time-comparison");

    public AuthService(UserMapper userMapper,
                       KnowledgeBaseMapper kbMapper,
                       PasswordEncoder passwordEncoder,
                       JwtUtil jwtUtil,
                       StringRedisTemplate redisTemplate) {
        this.userMapper = userMapper;
        this.kbMapper = kbMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.redisTemplate = redisTemplate;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> register(String username, String password, String nickname) {
        String cleanUsername = username.trim().toLowerCase();
        SysUser existing = userMapper.selectOne(
                Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, cleanUsername));
        if (existing != null) {
            throw new BusinessException(ErrorCode.CONFLICT, "用户名已存在");
        }
        SysUser user = new SysUser();
        user.setUsername(cleanUsername);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setNickname((nickname == null || nickname.isBlank()) ? cleanUsername : nickname.trim());
        user.setRole("USER");
        userMapper.insert(user);
        // Auto-create a default Knowledge Base for every newly registered user
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setUserId(user.getId());
        kb.setName("默认个人知识库");
        kb.setDescription("注册自动初始化的个人专属知识库，支持 PDF/DOCX/MD/TXT 与混合检索");
        kb.setChunkSize(450);
        kb.setChunkOverlap(80);
        kb.setDocCount(0);
        kbMapper.insert(kb);
        log.info("New user registered with default KB: id={}, username={}, kbId={}", user.getId(), user.getUsername(), kb.getId());
        return buildAuthPayload(user);
    }

    public Map<String, Object> login(String username, String password) {
        SysUser user = userMapper.selectOne(
                Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username.trim().toLowerCase()));
        boolean passwordMatches = user != null && passwordEncoder.matches(password, user.getPasswordHash());
        if (user == null) {
            // Run a BCrypt comparison against a dummy hash so the timing matches the real-user case.
            passwordEncoder.matches(password, DUMMY_BCRYPT_HASH);
        }
        if (!passwordMatches) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        return buildAuthPayload(user);
    }

    public void logout(AuthUser authUser) {
        if (authUser == null || authUser.getJti() == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(
                    JwtAuthFilter.BLACKLIST_PREFIX + authUser.getJti(),
                    "1",
                    Duration.ofSeconds(jwtUtil.getExpirationSeconds()));
        } catch (Exception e) {
            // Do not silently report success: the revocation must be surfaced so the caller knows
            // the old token may still be valid until natural expiry.
            log.error("Failed to record JWT logout blacklist in Redis: {}", e.getMessage());
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "令牌吊销失败，请稍后重试");
        }
    }

    public Map<String, Object> profile(Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户不存在");
        }
        return Map.of(
                "id", user.getId(),
                "username", user.getUsername(),
                "nickname", user.getNickname(),
                "role", user.getRole()
        );
    }

    private Map<String, Object> buildAuthPayload(SysUser user) {
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getRole());
        return Map.of(
                "token", token,
                "expiresIn", jwtUtil.getExpirationSeconds(),
                "user", Map.of(
                        "id", user.getId(),
                        "username", user.getUsername(),
                        "nickname", user.getNickname(),
                        "role", user.getRole()
                )
        );
    }
}
