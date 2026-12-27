package io.github.joe830507.mercato.iam.api;

/**
 * Thrown when a requested resource does not exist or is not accessible to the current buyer
 * (returning 404 without disclosing existence).
 */
public class ResourceNotFoundException extends RuntimeException {

    public ResourceNotFoundException(String message) {
        super(message);
    }
}
