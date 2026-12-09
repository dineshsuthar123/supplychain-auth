package com.supplychain.productservice.exception;

/** A known account-identity conflict, distinct from unavailable persistence. */
public final class RegistrationConflictException extends RuntimeException {
    public RegistrationConflictException() {
        super("Account details are already registered");
    }
}
