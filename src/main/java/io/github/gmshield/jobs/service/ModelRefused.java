package io.github.gmshield.jobs.service;

/**
 * The attempt gets no model (Story 9.2), thrown by {@link ModelChoices#resolve}: the claim rolls back without using an
 * attempt and the job ends {@code failed} with {@code job.provider_unavailable}. Its message is a short word for the log
 * line, naming nothing.
 */
public final class ModelRefused extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ModelRefused(String reason) {
        super(reason);
    }
}
