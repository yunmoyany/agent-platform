package com.agent.platform.security;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

public final class SecurityUtils {

    private SecurityUtils() {
    }

    public static AuthUser currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser u) {
            return u;
        }
        throw new BusinessException(ErrorCode.UNAUTHORIZED);
    }

    public static Long currentUserId() {
        return currentUser().getUserId();
    }

    public static boolean isAdmin() {
        return "ADMIN".equalsIgnoreCase(currentUser().getRole());
    }
}
