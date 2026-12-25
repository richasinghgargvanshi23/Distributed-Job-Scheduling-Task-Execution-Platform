package com.jobscheduler.controlplane.auth;

import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    private final AuthService auth;
    private final ClientAddress clientAddress;

    AuthController(AuthService auth, ClientAddress clientAddress) {
        this.auth = auth;
        this.clientAddress = clientAddress;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @ApiResponse(responseCode = "201", description = "The account was created", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", description = "Registration is disabled")
    @ApiResponse(responseCode = "409", description = "The username or email address is taken")
    @ApiResponse(responseCode = "429", description = "Too many registrations from this address")
    @SecurityRequirements
    UserResponse register(@Valid @RequestBody RegisterRequest request, HttpServletRequest http) {
        return auth.register(request, clientAddress.of(http));
    }

    @PostMapping("/login")
    @ApiResponse(responseCode = "200", description = "An access token", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "401", description = "Wrong username or password, or a disabled account")
    @ApiResponse(responseCode = "429", description = "Too many attempts")
    @SecurityRequirements
    LoginResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        return auth.login(request, clientAddress.of(http));
    }

    @GetMapping("/me")
    UserResponse me(@AuthenticationPrincipal CurrentUser currentUser) {
        return auth.currentUser(currentUser);
    }
}
