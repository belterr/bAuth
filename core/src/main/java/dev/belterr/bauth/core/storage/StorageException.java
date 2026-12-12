package dev.belterr.bauth.core.storage;

/** Failure reading from or writing to the database. */
public final class StorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
