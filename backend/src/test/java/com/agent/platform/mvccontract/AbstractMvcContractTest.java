package com.agent.platform.mvccontract;

import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.security.AuthUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import java.util.List;

/**
 * Shared wiring for standalone MockMvc contract tests:
 * <ul>
 *   <li>Builds a self-contained MockMvc via {@link MockMvcBuilders#standaloneSetup} — no Spring
 *       context, no real MySQL/Redis/Qdrant.</li>
 *   <li>Registers the project's real {@link GlobalExceptionHandler} so HTTP status / JSON error
 *       shape reflect production wiring.</li>
 *   <li>Attaches a JSR-303 validator so {@code @Valid} DTOs are actually validated.</li>
 *   <li>Populates/clears a simulated {@link SecurityContextHolder} authentication so
 *       {@code SecurityUtils.currentUserId()} resolves to a fixed principal.</li>
 * </ul>
 */
public abstract class AbstractMvcContractTest {

    /** Fixed authenticated principal used by every contract test. */
    protected static final Long AUTH_USER_ID = 1001L;
    protected static final String AUTH_USERNAME = "contract-tester";
    protected static final String AUTH_ROLE = "USER";

    protected MockMvc mockMvc;

    protected MockMvc buildMvc(Object... controllers) {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return MockMvcBuilders
                .standaloneSetup(controllers)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }

    @BeforeEach
    void setUpSecurityContext() {
        AuthUser principal = new AuthUser(AUTH_USER_ID, AUTH_USERNAME, AUTH_ROLE, "jti-contract-001");
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }
}
