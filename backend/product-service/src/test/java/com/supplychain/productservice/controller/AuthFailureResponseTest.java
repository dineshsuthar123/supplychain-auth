package com.supplychain.productservice.controller;

import com.supplychain.productservice.exception.GlobalExceptionHandler;
import com.supplychain.productservice.exception.RegistrationConflictException;
import com.supplychain.productservice.service.AuthService;
import com.supplychain.productservice.service.JwtService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.sql.SQLException;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthFailureResponseTest {
    private final AuthService auth = mock(AuthService.class);
    private final JwtService jwt = mock(JwtService.class);
    private MockMvc mvc;
    private static final String LOGIN = "{\"emailOrUsername\":\"operator\",\"password\":\"test-password\"}";
    private static final String REGISTER = "{\"username\":\"operator\",\"email\":\"operator@example.test\",\"password\":\"test-password\"}";

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(auth, jwt))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void invalidCredentialsAre401WithoutInternalExceptionText() throws Exception {
        doThrow(new BadCredentialsException("sensitive internal reason")).when(auth).login(any());
        mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid credentials"));
    }

    @Test
    void loginDatabaseFailureIs503AndProgrammingFailureIs500() throws Exception {
        doThrow(new DataAccessResourceFailureException("private database hostname")).when(auth).login(any());
        mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("The inspection database is temporarily unavailable"));
        doThrow(new IllegalStateException("private implementation detail")).when(auth).login(any());
        mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("The request could not be completed"));
    }

    @Test
    void registrationConflictsAre409IncludingDatabaseArbitratedRaces() throws Exception {
        doThrow(new RegistrationConflictException()).when(auth).register(any());
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON).content(REGISTER))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Account details are already registered"));
        doThrow(new DataIntegrityViolationException("private constraint detail",
                new SQLException("private constraint detail", "23505"))).when(auth).register(any());
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON).content(REGISTER))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REGISTRATION_CONFLICT"));
    }

    @Test
    void registrationPersistenceFailuresAreNotPresentedAsInvalidInput() throws Exception {
        doThrow(new DataAccessResourceFailureException("private hostname")).when(auth).register(any());
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON).content(REGISTER))
                .andExpect(status().isServiceUnavailable());
        doThrow(new DataIntegrityViolationException("unexpected constraint",
                new SQLException("unexpected constraint", "23503"))).when(auth).register(any());
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON).content(REGISTER))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void refreshOutagePreservesTheCookieButAnInvalidSessionClearsIt() throws Exception {
        doThrow(new DataAccessResourceFailureException("private hostname")).when(auth).refreshToken("credential");
        mvc.perform(post("/auth/refresh").cookie(new Cookie("refresh", "credential")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("Set-Cookie"));
        doThrow(new BadCredentialsException("internal reason")).when(auth).refreshToken("credential");
        mvc.perform(post("/auth/refresh").cookie(new Cookie("refresh", "credential")))
                .andExpect(status().isUnauthorized())
                .andExpect(cookie().maxAge("refresh", 0))
                .andExpect(jsonPath("$.message").value("Refresh session is invalid or expired"));
    }

    @Test
    void failedRevocationNeverReturnsLogoutSuccess() throws Exception {
        UUID id = UUID.randomUUID();
        when(jwt.getUserIdFromToken("access")).thenReturn(id);
        doThrow(new DataAccessResourceFailureException("private hostname")).when(auth).logout(id);
        mvc.perform(post("/auth/logout").header("Authorization", "Bearer access"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(cookie().maxAge("refresh", 0))
                .andExpect(jsonPath("$.message").doesNotExist())
                .andExpect(jsonPath("$.error").value("The inspection database is temporarily unavailable"));
    }

    @Test
    void successfulRevocationAcknowledgesLogoutAndClearsCookie() throws Exception {
        UUID id = UUID.randomUUID();
        when(jwt.getUserIdFromToken("access")).thenReturn(id);
        mvc.perform(post("/auth/logout").header("Authorization", "Bearer access"))
                .andExpect(status().isOk())
                .andExpect(cookie().maxAge("refresh", 0));
        verify(auth).logout(id);
    }

    @Test
    void currentUserDatabaseFailureIsNotMisreportedAsAnInvalidSession() throws Exception {
        when(auth.getCurrentUser("access")).thenThrow(new DataAccessResourceFailureException("private hostname"));
        mvc.perform(get("/auth/me").header("Authorization", "Bearer access"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void transactionAcquisitionAndDeadlineFailuresAre503() throws Exception {
        for (RuntimeException failure : new RuntimeException[]{
                new org.springframework.transaction.CannotCreateTransactionException("private connection detail"),
                new org.springframework.transaction.TransactionTimedOutException("private query detail")}) {
            doThrow(failure).when(auth).login(any());
            mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(LOGIN))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error").value("The inspection database is temporarily unavailable"));
        }
    }

    @Test
    void malformedJsonRemainsAClientError() throws Exception {
        mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(auth);
    }
}
