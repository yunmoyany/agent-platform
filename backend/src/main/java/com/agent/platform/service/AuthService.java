package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.UserMapper;
import com.agent.platform.security.AuthUser;
import com.agent.platform.security.JwtAuthFilter;
import com.agent.platform.security.JwtUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;

@Slf4j
@Service
public class AuthService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtil jwtUtil;
    private final StringRedisTemplate redisTemplate;

    public AuthService(UserMapper userMapper,
                       PasswordEncoder passwordEncoder,
                       JwtUtil jwtUtil,
                       StringRedisTemplate redisTemplate) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtil = jwtUtil;
        this.redisTemplate = redisTemplate;
    }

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
        log.info("New user registered: id={}, username={}", user.getId(), user.getUsername());
        return buildAuthPayload(user);
    }

    public Map<String, Object> login(String username, String password) {
        SysUser user = userMapper.selectOne(
                Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username.trim().toLowerCase()));
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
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
            log.warn("Failed to record JWT logout blacklist in Redis: {}", e.getMessage());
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
