package com.medroute.auth;

import com.medroute.auth.AuthModels.AuthResponse;
import com.medroute.auth.AuthModels.GoogleRequest;
import com.medroute.auth.AuthModels.LoginRequest;
import com.medroute.auth.AuthModels.ProfileUpdateRequest;
import com.medroute.auth.AuthModels.PhoneOtpRequest;
import com.medroute.auth.AuthModels.PhoneOtpResponse;
import com.medroute.auth.AuthModels.PhoneOtpVerifyRequest;
import com.medroute.auth.AuthModels.PatientPhoneSignInRequest;
import com.medroute.auth.AuthModels.RegisterRequest;
import com.medroute.auth.AuthModels.UserProfile;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService authService;
    private final PhoneOtpService phoneOtpService;

    public AuthController(AuthService authService, PhoneOtpService phoneOtpService) {
        this.authService = authService;
        this.phoneOtpService = phoneOtpService;
    }

    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(201).body(authService.register(request));
    }

    @PostMapping("/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    @PostMapping("/google")
    public AuthResponse google(@Valid @RequestBody GoogleRequest request) {
        return authService.googleLogin(request.credential());
    }

    @PostMapping("/phone/request-otp")
    public PhoneOtpResponse requestPhoneOtp(@Valid @RequestBody PhoneOtpRequest request) {
        return phoneOtpService.request(request.fullName(), request.phone());
    }

    @PostMapping("/phone/verify-otp")
    public AuthResponse verifyPhoneOtp(@Valid @RequestBody PhoneOtpVerifyRequest request) {
        return phoneOtpService.verify(request.phone(), request.otp());
    }

    @PostMapping("/phone/sign-in")
    public AuthResponse signInPatientByPhone(@Valid @RequestBody PatientPhoneSignInRequest request) {
        return authService.signInPatientByPhone(request);
    }

    @GetMapping("/me")
    public UserProfile me(Authentication authentication) {
        CurrentUser user = CurrentUser.from(authentication);
        if (user == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNAUTHORIZED, "Sign-in is required.");
        }
        return authService.getProfile(user.id());
    }

    @PutMapping("/profile")
    public UserProfile updateProfile(
            Authentication authentication,
            @Valid @RequestBody ProfileUpdateRequest request) {
        CurrentUser user = CurrentUser.from(authentication);
        if (user == null || !"PATIENT".equals(user.role())) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "Patient access is required.");
        }
        return authService.updateProfile(user.id(), request);
    }
}
