package com.agent.auth.controller;

import com.agent.auth.dto.AuthResponse;
import com.agent.auth.dto.LoginRequest;
import com.agent.auth.dto.RegisterRequest;
import com.agent.auth.entity.User;
import com.agent.auth.mapper.UserMapper;
import com.agent.auth.security.JwtAuthFilter;
import com.agent.auth.security.JwtTokenProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** 用户名长度与字符约束：中英文、数字、下划线 */
    private static final int USERNAME_MIN = 3;
    private static final int USERNAME_MAX = 20;
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[\\p{L}\\p{N}_]+$");

    private static final int PASSWORD_MIN = 6;
    private static final int PASSWORD_MAX = 64;
    private static final int DISPLAY_NAME_MAX = 50;

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final JwtAuthFilter jwtAuthFilter;

    public AuthController(UserMapper userMapper,
                          PasswordEncoder passwordEncoder,
                          JwtTokenProvider jwtTokenProvider,
                          JwtAuthFilter jwtAuthFilter) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
        this.jwtAuthFilter = jwtAuthFilter;
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(@RequestBody RegisterRequest request) {
        String username = trimToNull(request.getUsername());
        String password = request.getPassword();

        String validationError = validateRegistration(username, password);
        if (validationError != null) {
            return ResponseEntity.badRequest().body(Map.of("error", validationError));
        }

        if (userMapper.countByUsername(username) > 0) {
            return usernameTaken();
        }

        String displayName = normalizeDisplayName(request.getDisplayName(), username);

        try {
            User user = new User(username, passwordEncoder.encode(password), displayName);
            userMapper.insert(user);

            String token = jwtTokenProvider.generateToken(user.getId(), user.getUsername());
            return ResponseEntity.ok(new AuthResponse(token, user.getUsername(), user.getDisplayName(), user.getRole()));
        } catch (DuplicateKeyException e) {
            // 并发注册同一用户名：count 检查存在竞态，最终由 users.uk_users_username 兜底
            return usernameTaken();
        }
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest request) {
        String username = trimToNull(request.getUsername());
        String password = request.getPassword();

        if (username == null || password == null || password.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "用户名和密码不能为空"));
        }

        User user = userMapper.findByUsername(username).orElse(null);
        // 用户不存在与密码错误返回同一句提示，避免账号枚举
        if (user == null || !passwordEncoder.matches(password, user.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "用户名或密码错误"));
        }

        String token = jwtTokenProvider.generateToken(user.getId(), user.getUsername());
        return ResponseEntity.ok(new AuthResponse(token, user.getUsername(), user.getDisplayName(), user.getRole()));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(@RequestHeader("Authorization") String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "缺少 Token"));
        }
        String token = authHeader.substring(7);
        jwtAuthFilter.blacklist(token);
        return ResponseEntity.ok(Map.of("message", "退出成功"));
    }

    // ------------------------------------------------------------

    private String validateRegistration(String username, String password) {
        if (username == null) {
            return "用户名不能为空";
        }
        if (username.length() < USERNAME_MIN || username.length() > USERNAME_MAX) {
            return "用户名长度需在 " + USERNAME_MIN + "-" + USERNAME_MAX + " 个字符之间";
        }
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            return "用户名只能包含中英文、数字和下划线";
        }
        if (password == null || password.isBlank()) {
            return "密码不能为空";
        }
        if (password.length() < PASSWORD_MIN || password.length() > PASSWORD_MAX) {
            return "密码长度需在 " + PASSWORD_MIN + "-" + PASSWORD_MAX + " 个字符之间";
        }
        return null;
    }

    private String normalizeDisplayName(String raw, String username) {
        String displayName = trimToNull(raw);
        if (displayName == null) {
            return username;
        }
        return displayName.length() > DISPLAY_NAME_MAX
                ? displayName.substring(0, DISPLAY_NAME_MAX)
                : displayName;
    }

    private ResponseEntity<?> usernameTaken() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "用户名已存在"));
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
